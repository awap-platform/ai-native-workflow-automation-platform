package com.awap.identity.infrastructure;

import com.awap.common.api.AwapException;
import com.awap.common.api.ErrorCode;
import com.awap.identity.application.SamlAssertion;
import java.io.ByteArrayInputStream;
import java.io.StringReader;
import java.security.PublicKey;
import java.security.cert.CertificateFactory;
import java.security.cert.X509Certificate;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Base64;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import javax.xml.crypto.dsig.XMLSignature;
import javax.xml.crypto.dsig.XMLSignatureException;
import javax.xml.crypto.dsig.XMLSignatureFactory;
import javax.xml.crypto.dsig.dom.DOMValidateContext;
import javax.xml.parsers.DocumentBuilderFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Component;
import org.w3c.dom.Document;
import org.w3c.dom.Element;
import org.w3c.dom.Node;
import org.w3c.dom.NodeList;
import org.xml.sax.InputSource;

/**
 * Strict SAML 2.0 Response validator.
 *
 * <p>Security rules enforced in one place:
 *
 * <ul>
 *   <li>DTDs and external entities are disabled before parsing (no XXE).
 *   <li>Exactly one assertion is accepted, and it (or its containing Response) must carry a valid
 *       XML signature over that exact element id — the SignedInfo reference must point at it.
 *   <li>All XML ID attributes must be unique, which defeats signature-wrapping duplicates.
 *   <li>Issuer, audience, Destination, Recipient, InResponseTo, NotBefore and NotOnOrAfter are
 *       checked with a bounded clock-skew allowance (UTC instants only).
 * </ul>
 */
@Component
public class SamlAssertionValidator {

  private static final String SAML_PROTOCOL = "urn:oasis:names:tc:SAML:2.0:protocol";
  private static final String SAML_ASSERTION = "urn:oasis:names:tc:SAML:2.0:assertion";
  private static final String XMLDSIG = "http://www.w3.org/2000/09/xmldsig#";
  private static final String STATUS_SUCCESS = "urn:oasis:names:tc:SAML:2.0:status:Success";
  private static final List<String> EMAIL_ATTRIBUTES =
      List.of(
          "email", "mail", "http://schemas.xmlsoap.org/ws/2005/05/identity/claims/emailaddress");
  private static final List<String> NAME_ATTRIBUTES =
      List.of("name", "displayName", "http://schemas.xmlsoap.org/ws/2005/05/identity/claims/name");

  private final Duration clockSkew;

  public SamlAssertionValidator(
      @Value("${awap.sso.clock-skew-seconds:120}") long clockSkewSeconds) {
    this.clockSkew = Duration.ofSeconds(Math.max(clockSkewSeconds, 0));
  }

  public SamlAssertion validate(
      String xml,
      String certificatePem,
      String expectedIssuer,
      String spEntityId,
      String acsUrl,
      String expectedRequestId,
      Instant now) {
    Document document = parse(xml);
    Element response = document.getDocumentElement();
    if (!is(response, SAML_PROTOCOL, "Response")) {
      throw invalid("The SAML document root is not a Response.");
    }
    requireSuccessStatus(response);
    String destination = response.getAttribute("Destination");
    if (!destination.isBlank() && !destination.equals(acsUrl)) {
      throw invalid("The SAML Response Destination does not match the ACS URL.");
    }
    List<Element> assertions = elements(response, SAML_ASSERTION, "Assertion");
    if (assertions.size() != 1) {
      throw invalid("The SAML Response must contain exactly one Assertion.");
    }
    Element assertion = assertions.get(0);
    PublicKey signingKey = publicKey(certificatePem);
    Element responseSignature = directChild(response, XMLDSIG, "Signature");
    Element assertionSignature = directChild(assertion, XMLDSIG, "Signature");
    if (responseSignature == null && assertionSignature == null) {
      throw invalid("The SAML assertion is not signed.");
    }
    if (assertionSignature != null) {
      verifySignature(document, assertionSignature, assertion, signingKey);
    }
    if (responseSignature != null) {
      verifySignature(document, responseSignature, response, signingKey);
    }
    String assertionId = assertion.getAttribute("ID");
    if (assertionId.isBlank()) {
      throw invalid("The SAML assertion has no ID.");
    }
    if (!expectedIssuer.equals(text(directChild(assertion, SAML_ASSERTION, "Issuer")))) {
      throw invalid("The SAML assertion issuer does not match the provider.");
    }
    Instant expiration = validateConditions(assertion, spEntityId, acsUrl, expectedRequestId, now);
    String subject = text(findFirst(assertion, SAML_ASSERTION, "NameID"));
    if (subject.isBlank()) {
      throw invalid("The SAML assertion has no Subject NameID.");
    }
    Map<String, List<String>> attributes = attributes(assertion);
    String email = firstAttribute(attributes, EMAIL_ATTRIBUTES);
    if (email.isBlank() && subject.contains("@")) {
      email = subject;
    }
    if (email.isBlank()) {
      throw invalid("The SAML assertion does not contain an e-mail attribute.");
    }
    String fullName = firstAttribute(attributes, NAME_ATTRIBUTES);
    return new SamlAssertion(
        assertionId, subject, email, fullName.isBlank() ? email : fullName, attributes, expiration);
  }

  private Document parse(String xml) {
    if (xml == null || xml.isBlank()) {
      throw invalid("The SAML Response is empty.");
    }
    try {
      DocumentBuilderFactory factory = DocumentBuilderFactory.newInstance();
      factory.setNamespaceAware(true);
      factory.setFeature("http://apache.org/xml/features/disallow-doctype-decl", true);
      factory.setFeature("http://xml.org/sax/features/external-general-entities", false);
      factory.setFeature("http://xml.org/sax/features/external-parameter-entities", false);
      factory.setFeature("http://apache.org/xml/features/nonvalidating/load-external-dtd", false);
      factory.setXIncludeAware(false);
      factory.setExpandEntityReferences(false);
      return factory.newDocumentBuilder().parse(new InputSource(new StringReader(xml)));
    } catch (Exception ex) {
      throw invalid("The SAML Response could not be parsed.");
    }
  }

  private static void requireSuccessStatus(Element response) {
    Element status = directChild(response, SAML_PROTOCOL, "Status");
    if (status == null) {
      throw invalid("The SAML Response has no Status.");
    }
    Element statusCode = directChild(status, SAML_PROTOCOL, "StatusCode");
    if (statusCode == null || !STATUS_SUCCESS.equals(statusCode.getAttribute("Value"))) {
      throw invalid("The SAML Response status is not Success.");
    }
  }

  private Instant validateConditions(
      Element assertion, String spEntityId, String acsUrl, String expectedRequestId, Instant now) {
    Element conditions = directChild(assertion, SAML_ASSERTION, "Conditions");
    if (conditions == null) {
      throw invalid("The SAML assertion has no Conditions.");
    }
    String notOnOrAfterRaw = conditions.getAttribute("NotOnOrAfter");
    if (notOnOrAfterRaw.isBlank()) {
      throw invalid("The SAML Conditions have no NotOnOrAfter.");
    }
    Instant notOnOrAfter = parseInstant(notOnOrAfterRaw);
    if (!now.minus(clockSkew).isBefore(notOnOrAfter)) {
      throw invalid("The SAML assertion has expired.");
    }
    String notBeforeRaw = conditions.getAttribute("NotBefore");
    if (!notBeforeRaw.isBlank() && now.plus(clockSkew).isBefore(parseInstant(notBeforeRaw))) {
      throw invalid("The SAML assertion is not yet valid.");
    }
    List<Element> audiences = elements(conditions, SAML_ASSERTION, "Audience");
    if (audiences.stream()
        .noneMatch(audience -> spEntityId.equals(audience.getTextContent().trim()))) {
      throw invalid("The SAML assertion audience does not include this service provider.");
    }
    validateSubjectConfirmation(assertion, acsUrl, expectedRequestId, now);
    return notOnOrAfter.plus(clockSkew);
  }

  private void validateSubjectConfirmation(
      Element assertion, String acsUrl, String expectedRequestId, Instant now) {
    List<Element> confirmations = elements(assertion, SAML_ASSERTION, "SubjectConfirmationData");
    boolean matched = false;
    for (Element data : confirmations) {
      String recipient = data.getAttribute("Recipient");
      if (!recipient.isBlank() && !recipient.equals(acsUrl)) {
        throw invalid("The SAML SubjectConfirmationData Recipient does not match the ACS URL.");
      }
      String inResponseTo = data.getAttribute("InResponseTo");
      if (!inResponseTo.isBlank() && !inResponseTo.equals(expectedRequestId)) {
        throw invalid("The SAML InResponseTo does not match this sign-in request.");
      }
      if (!inResponseTo.isBlank() && inResponseTo.equals(expectedRequestId)) {
        matched = true;
      }
      String expiryRaw = data.getAttribute("NotOnOrAfter");
      if (!expiryRaw.isBlank() && !now.minus(clockSkew).isBefore(parseInstant(expiryRaw))) {
        throw invalid("The SAML SubjectConfirmationData has expired.");
      }
    }
    if (!matched) {
      throw invalid("The SAML assertion is not bound to this sign-in request.");
    }
  }

  private Map<String, List<String>> attributes(Element assertion) {
    Map<String, List<String>> attributes = new LinkedHashMap<>();
    for (Element attribute : elements(assertion, SAML_ASSERTION, "Attribute")) {
      String name = attribute.getAttribute("Name").trim();
      if (name.isBlank()) {
        continue;
      }
      List<String> values = new ArrayList<>();
      NodeList children = attribute.getChildNodes();
      for (int i = 0; i < children.getLength(); i++) {
        Node node = children.item(i);
        if (node instanceof Element element && is(element, SAML_ASSERTION, "AttributeValue")) {
          values.add(element.getTextContent().trim());
        }
      }
      if (!values.isEmpty()) {
        attributes.put(name, values);
      }
    }
    return attributes;
  }

  private void verifySignature(
      Document document, Element signatureElement, Element signedElement, PublicKey key) {
    String signedId = signedElement.getAttribute("ID");
    if (signedId.isBlank()) {
      throw invalid("The signed SAML element has no ID.");
    }
    try {
      DOMValidateContext context = new DOMValidateContext(key, signatureElement);
      context.setProperty("org.jcp.xml.dsig.secureValidation", Boolean.TRUE);
      Map<String, Element> seen = new HashMap<>();
      NodeList all = document.getElementsByTagName("*");
      for (int i = 0; i < all.getLength(); i++) {
        if (all.item(i) instanceof Element element && element.hasAttribute("ID")) {
          String id = element.getAttribute("ID");
          if (seen.put(id, element) != null) {
            throw invalid("Duplicate XML ID attribute in the SAML document.");
          }
          context.setIdAttributeNS(element, null, "ID");
        }
      }
      XMLSignatureFactory factory = XMLSignatureFactory.getInstance("DOM");
      XMLSignature signature = factory.unmarshalXMLSignature(context);
      var references = signature.getSignedInfo().getReferences();
      if (references.size() != 1 || !("#" + signedId).equals(references.get(0).getURI())) {
        throw invalid("The XML signature does not cover the SAML assertion.");
      }
      if (!signature.validate(context)) {
        throw invalid("The SAML XML signature is invalid.");
      }
    } catch (AwapException ex) {
      throw ex;
    } catch (XMLSignatureException ex) {
      throw invalid("The SAML XML signature could not be verified.");
    } catch (javax.xml.crypto.MarshalException ex) {
      throw invalid("The SAML XML signature could not be read.");
    } catch (RuntimeException ex) {
      throw invalid("The SAML XML signature could not be verified.");
    }
  }

  private PublicKey publicKey(String certificatePem) {
    try {
      String base64 =
          certificatePem
              .replace("-----BEGIN CERTIFICATE-----", "")
              .replace("-----END CERTIFICATE-----", "")
              .replaceAll("\\s", "");
      byte[] der = Base64.getDecoder().decode(base64);
      X509Certificate certificate =
          (X509Certificate)
              CertificateFactory.getInstance("X.509")
                  .generateCertificate(new ByteArrayInputStream(der));
      if (certificate == null) {
        throw invalid("The SAML signing certificate is invalid.");
      }
      return certificate.getPublicKey();
    } catch (java.security.cert.CertificateException | IllegalArgumentException ex) {
      throw invalid("The SAML signing certificate is invalid.");
    }
  }

  private static List<Element> elements(Element parent, String namespace, String localName) {
    List<Element> result = new ArrayList<>();
    NodeList nodes = parent.getElementsByTagNameNS(namespace, localName);
    for (int i = 0; i < nodes.getLength(); i++) {
      if (nodes.item(i) instanceof Element element) {
        result.add(element);
      }
    }
    return result;
  }

  private static Element directChild(Element parent, String namespace, String localName) {
    NodeList children = parent.getChildNodes();
    for (int i = 0; i < children.getLength(); i++) {
      if (children.item(i) instanceof Element element && is(element, namespace, localName)) {
        return element;
      }
    }
    return null;
  }

  private static Element findFirst(Element parent, String namespace, String localName) {
    NodeList nodes = parent.getElementsByTagNameNS(namespace, localName);
    for (int i = 0; i < nodes.getLength(); i++) {
      if (nodes.item(i) instanceof Element element) {
        return element;
      }
    }
    return null;
  }

  private static boolean is(Element element, String namespace, String localName) {
    return namespace.equals(element.getNamespaceURI()) && localName.equals(element.getLocalName());
  }

  private static String text(Element element) {
    return element == null ? "" : element.getTextContent().trim();
  }

  private static String firstAttribute(Map<String, List<String>> attributes, List<String> keys) {
    for (String key : keys) {
      for (Map.Entry<String, List<String>> entry : attributes.entrySet()) {
        if (entry.getKey().equalsIgnoreCase(key)) {
          for (String value : entry.getValue()) {
            if (value != null && !value.isBlank()) {
              return value.trim();
            }
          }
        }
      }
    }
    return "";
  }

  private static Instant parseInstant(String value) {
    try {
      return Instant.parse(value.trim());
    } catch (RuntimeException ex) {
      throw invalid("The SAML assertion contains an invalid timestamp.");
    }
  }

  private static AwapException invalid(String detail) {
    return new AwapException(ErrorCode.SSO_ASSERTION_INVALID, HttpStatus.UNAUTHORIZED, detail);
  }
}
