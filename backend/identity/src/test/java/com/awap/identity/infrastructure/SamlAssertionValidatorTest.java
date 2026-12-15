package com.awap.identity.infrastructure;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.awap.common.api.AwapException;
import com.awap.common.api.ErrorCode;
import com.awap.identity.application.SamlAssertion;
import com.awap.identity.testsupport.TestCertificates;
import java.io.StringReader;
import java.io.StringWriter;
import java.security.PrivateKey;
import java.time.Instant;
import java.util.Collections;
import java.util.List;
import javax.xml.crypto.dsig.CanonicalizationMethod;
import javax.xml.crypto.dsig.DigestMethod;
import javax.xml.crypto.dsig.Reference;
import javax.xml.crypto.dsig.SignedInfo;
import javax.xml.crypto.dsig.Transform;
import javax.xml.crypto.dsig.XMLSignatureFactory;
import javax.xml.crypto.dsig.dom.DOMSignContext;
import javax.xml.crypto.dsig.spec.C14NMethodParameterSpec;
import javax.xml.crypto.dsig.spec.TransformParameterSpec;
import javax.xml.parsers.DocumentBuilderFactory;
import javax.xml.transform.TransformerFactory;
import javax.xml.transform.dom.DOMSource;
import javax.xml.transform.stream.StreamResult;
import org.junit.jupiter.api.Test;
import org.w3c.dom.Document;
import org.w3c.dom.Element;
import org.xml.sax.InputSource;

class SamlAssertionValidatorTest {

  private static final String P = "urn:oasis:names:tc:SAML:2.0:protocol";
  private static final String A = "urn:oasis:names:tc:SAML:2.0:assertion";
  private static final String STATUS_OK = "urn:oasis:names:tc:SAML:2.0:status:Success";
  private static final String ISSUER = "https://idp.example.test";
  private static final String SP = "https://app.example.test/saml";
  private static final String ACS = "https://app.example.test/api/v1/auth/sso/saml/acs";
  private static final String REQUEST_ID = "_req1";
  private static final Instant NOW = Instant.parse("2026-12-01T10:00:00Z");

  private final TestCertificates.KeyMaterial keys = TestCertificates.selfSigned();
  private final SamlAssertionValidator validator = new SamlAssertionValidator(120);

  private static String assertion(
      String id,
      String issuer,
      String notBefore,
      String notOnOrAfter,
      String audience,
      String recipient,
      String inResponseTo,
      String email,
      String name,
      String nameId,
      String confirmationExpiry) {
    return "<saml2:Assertion xmlns:saml2=\""
        + A
        + "\" ID=\""
        + id
        + "\" IssueInstant=\""
        + NOW
        + "\" Version=\"2.0\"><saml2:Issuer>"
        + issuer
        + "</saml2:Issuer><saml2:Subject><saml2:NameID>"
        + nameId
        + "</saml2:NameID><saml2:SubjectConfirmation Method=\"urn:oasis:names:tc:SAML:2.0:cm:bearer\">"
        + "<saml2:SubjectConfirmationData InResponseTo=\""
        + inResponseTo
        + "\" Recipient=\""
        + recipient
        + "\" NotOnOrAfter=\""
        + confirmationExpiry
        + "\"/></saml2:SubjectConfirmation></saml2:Subject>"
        + "<saml2:Conditions NotBefore=\""
        + notBefore
        + "\" NotOnOrAfter=\""
        + notOnOrAfter
        + "\"><saml2:AudienceRestriction><saml2:Audience>"
        + audience
        + "</saml2:Audience></saml2:AudienceRestriction></saml2:Conditions>"
        + "<saml2:AttributeStatement>"
        + "<saml2:Attribute Name=\"email\"><saml2:AttributeValue>"
        + email
        + "</saml2:AttributeValue></saml2:Attribute>"
        + "<saml2:Attribute Name=\"name\"><saml2:AttributeValue>"
        + name
        + "</saml2:AttributeValue></saml2:Attribute>"
        + "<saml2:Attribute Name=\"roles\"><saml2:AttributeValue>manager</saml2:AttributeValue></saml2:Attribute>"
        + "</saml2:AttributeStatement></saml2:Assertion>";
  }

  private static String defaultAssertion() {
    return assertion(
        "_a1",
        ISSUER,
        NOW.minusSeconds(60).toString(),
        NOW.plusSeconds(300).toString(),
        SP,
        ACS,
        REQUEST_ID,
        "ada@example.test",
        "Ada Lovelace",
        "ada@idp.test",
        NOW.plusSeconds(300).toString());
  }

  private static String response(String status, String destination, String body) {
    return "<saml2p:Response xmlns:saml2p=\""
        + P
        + "\" xmlns:saml2=\""
        + A
        + "\" ID=\"_resp\" Version=\"2.0\" IssueInstant=\""
        + NOW
        + "\" Destination=\""
        + destination
        + "\"><saml2:Issuer>"
        + ISSUER
        + "</saml2:Issuer><saml2p:Status><saml2p:StatusCode Value=\""
        + status
        + "\"/></saml2p:Status>"
        + body
        + "</saml2p:Response>";
  }

  @Test
  void acceptsAValidSignedAssertionAndExtractsIdentityAttributes() throws Exception {
    String xml = signedResponse(defaultAssertion(), true, false);

    SamlAssertion result = verify(xml);

    assertThat(result.assertionId()).isEqualTo("_a1");
    assertThat(result.subject()).isEqualTo("ada@idp.test");
    assertThat(result.email()).isEqualTo("ada@example.test");
    assertThat(result.fullName()).isEqualTo("Ada Lovelace");
    assertThat(result.attributes().get("roles")).containsExactly("manager");
    assertThat(result.expiresAt()).isEqualTo(NOW.plusSeconds(420));
  }

  @Test
  void acceptsAResponseSignedAssertionWithoutItsOwnSignature() throws Exception {
    assertThat(verify(signedResponse(defaultAssertion(), false, true)).email())
        .isEqualTo("ada@example.test");
  }

  @Test
  void rejectsTamperedUnsignedAndDuplicateIdDocuments() throws Exception {
    String signed = signedResponse(defaultAssertion(), true, false);
    assertInvalid(() -> verify(signed.replace("ada@example.test", "evil@example.test")));
    assertInvalid(() -> verify(response(STATUS_OK, ACS, defaultAssertion())));
    assertInvalid(
        () ->
            verify(
                response(
                    STATUS_OK,
                    ACS,
                    defaultAssertion()
                        + defaultAssertion().replace("</saml2:Assertion>", "</saml2:Assertion>"))));
  }

  @Test
  void rejectsWrappedDuplicateIdsAndTamperedSignatures() throws Exception {
    String signed = signedResponse(defaultAssertion(), true, false);
    String extra =
        "<saml2:Assertion xmlns:saml2=\""
            + A
            + "\" ID=\"_a1\" Version=\"2.0\"><saml2:Issuer>evil</saml2:Issuer></saml2:Assertion>";
    assertInvalid(() -> verify(signed.replace("</saml2p:Response>", extra + "</saml2p:Response>")));
    int start = signed.indexOf('>', signed.indexOf("SignatureValue")) + 1;
    char flipped = signed.charAt(start) == 'A' ? 'B' : 'A';
    String tampered = signed.substring(0, start) + flipped + signed.substring(start + 1);
    assertInvalid(() -> verify(tampered));
  }

  @Test
  void rejectsExpiredFutureAndSkewedAssertions() throws Exception {
    assertInvalid(
        () ->
            verify(
                signedResponse(
                    assertion(
                        "_a1",
                        ISSUER,
                        NOW.minusSeconds(600).toString(),
                        NOW.minusSeconds(300).toString(),
                        SP,
                        ACS,
                        REQUEST_ID,
                        "ada@example.test",
                        "Ada",
                        "ada@idp.test",
                        NOW.minusSeconds(300).toString()),
                    true,
                    false)));
    assertInvalid(
        () ->
            verify(
                signedResponse(
                    assertion(
                        "_a1",
                        ISSUER,
                        NOW.plusSeconds(600).toString(),
                        NOW.plusSeconds(900).toString(),
                        SP,
                        ACS,
                        REQUEST_ID,
                        "ada@example.test",
                        "Ada",
                        "ada@idp.test",
                        NOW.plusSeconds(900).toString()),
                    true,
                    false)));
    String skewed =
        signedResponse(
            assertion(
                "_a1",
                ISSUER,
                NOW.minusSeconds(600).toString(),
                NOW.minusSeconds(60).toString(),
                SP,
                ACS,
                REQUEST_ID,
                "ada@example.test",
                "Ada",
                "ada@idp.test",
                NOW.minusSeconds(60).toString()),
            true,
            false);
    assertThat(verify(skewed).email()).isEqualTo("ada@example.test");
  }

  @Test
  void rejectsIssuerAudienceDestinationRecipientAndInResponseToMismatches() throws Exception {
    assertInvalid(
        () ->
            verify(
                signedResponse(
                    defaultAssertion().replace(ISSUER, "https://evil.example"), true, false)));
    assertInvalid(
        () ->
            verify(
                signedResponse(
                    defaultAssertion().replace(SP, "https://other.example"), true, false)));
    assertInvalid(
        () ->
            verify(
                signedResponse(defaultAssertion(), true, false)
                    .replace(ACS, "https://wrong.example")));
    assertInvalid(
        () ->
            verify(
                signedResponse(
                    defaultAssertion().replace(ACS, "https://wrong.example"), true, false)));
    assertInvalid(
        () ->
            verify(signedResponse(defaultAssertion().replace(REQUEST_ID, "_other"), true, false)));
    String noResponseTo =
        signedResponse(
            defaultAssertion()
                .replace(" InResponseTo=\"" + REQUEST_ID + "\"", "")
                .replace(" Recipient=\"" + ACS + "\"", ""),
            true,
            false);
    assertInvalid(() -> verify(noResponseTo));
  }

  @Test
  void rejectsProtocolStructureAndCertificateErrors() throws Exception {
    assertInvalid(() -> verify(""));
    assertInvalid(() -> verify("<not-xml"));
    assertInvalid(
        () ->
            verify(
                "<?xml version=\"1.0\"?><!DOCTYPE x [<!ENTITY e SYSTEM \"file:///etc/passwd\">]>"
                    + response(STATUS_OK, ACS, defaultAssertion())));
    assertInvalid(() -> verify(signedResponse(defaultAssertion(), false, false)));
    assertInvalid(
        () ->
            verify(
                response(
                    "urn:oasis:names:tc:SAML:2.0:status:Responder", ACS, signedAssertionOnly())));
    assertInvalid(
        () -> verify(response(STATUS_OK, ACS, signedAssertionOnly()).replace("Status", "Other")));
    assertInvalid(
        () ->
            verify(
                response(
                    STATUS_OK,
                    ACS,
                    signedAssertionOnly() + signedAssertionOnly().replace("_a1", "_a2"))));
    String assertionDocument = signedAssertionOnly();
    assertInvalid(
        () -> verify(assertionDocument.substring(assertionDocument.indexOf("<saml2:Assertion"))));
    assertInvalid(
        () ->
            validator.validate(
                signedResponse(defaultAssertion(), true, false),
                "bad-cert",
                ISSUER,
                SP,
                ACS,
                REQUEST_ID,
                NOW));
    assertInvalid(
        () ->
            validator.validate(
                signedResponse(defaultAssertion(), true, false),
                "-----BEGIN CERTIFICATE-----\nAAAA\n-----END CERTIFICATE-----",
                ISSUER,
                SP,
                ACS,
                REQUEST_ID,
                NOW));
  }

  @Test
  void rejectsMissingOrMalformedConditions() throws Exception {
    assertInvalid(
        () ->
            verify(
                signedResponse(
                    defaultAssertion().replaceAll("<saml2:Conditions.*?</saml2:Conditions>", ""),
                    true,
                    false)));
    assertInvalid(
        () ->
            verify(
                signedResponse(
                    defaultAssertion().replaceAll(" NotOnOrAfter=\"[^\"]*\"", ""), true, false)));
    assertInvalid(
        () ->
            verify(
                signedResponse(
                    defaultAssertion().replace(SP, "https://other.example"), true, false)));
    assertInvalid(
        () ->
            verify(
                signedResponse(
                    defaultAssertion().replace(NOW.plusSeconds(300).toString(), "not-a-timestamp"),
                    true,
                    false)));
  }

  @Test
  void rejectsMissingNameIdEmailAndInvalidAttributeStatements() throws Exception {
    assertInvalid(
        () -> verify(signedResponse(defaultAssertion().replace("ada@idp.test", ""), true, false)));
    assertInvalid(
        () ->
            verify(
                signedResponse(
                    defaultAssertion()
                        .replace("ada@example.test", "")
                        .replace("ada@idp.test", "subject-1"),
                    true,
                    false)));
    String noEmailAttribute =
        defaultAssertion()
            .replace(
                "<saml2:Attribute Name=\"email\"><saml2:AttributeValue>ada@example.test</saml2:AttributeValue></saml2:Attribute>",
                "<saml2:Attribute Name=\" \"><saml2:AttributeValue>/</saml2:AttributeValue></saml2:Attribute>")
            .replace("Ada Lovelace", "");
    SamlAssertion result = verify(signedResponse(noEmailAttribute, true, false));
    assertThat(result.email()).isEqualTo("ada@idp.test");
    assertThat(result.fullName()).isEqualTo("ada@idp.test");
  }

  @Test
  void rejectsAssertionsWithoutIdOrNameId() throws Exception {
    String noId = defaultAssertion().replace(" ID=\"_a1\"", "");
    assertInvalid(() -> verify(signedResponse(noId, false, true)));

    String noNameId = defaultAssertion().replaceAll("<saml2:NameID>.*?</saml2:NameID>", "");
    assertInvalid(() -> verify(signedResponse(noNameId, true, false)));
  }

  @Test
  void rejectsAnExpiredSubjectConfirmationData() throws Exception {
    String expiredConfirmation =
        assertion(
            "_a1",
            ISSUER,
            NOW.minusSeconds(60).toString(),
            NOW.plusSeconds(300).toString(),
            SP,
            ACS,
            REQUEST_ID,
            "ada@example.test",
            "Ada",
            "ada@idp.test",
            NOW.minusSeconds(300).toString());
    assertInvalid(() -> verify(signedResponse(expiredConfirmation, true, false)));
  }

  @Test
  void rejectsDuplicateIdsSignatureReferenceMismatchAndMalformedSignatures() throws Exception {
    String signed = signedResponse(defaultAssertion(), true, false);
    assertInvalid(() -> verify(signed.replace("<saml2:Issuer>", "<saml2:Issuer ID=\"_a1\">")));

    String responseSigned = signedResponse(defaultAssertion(), false, true);
    assertInvalid(() -> verify(responseSigned.replace("ID=\"_resp\"", "ID=\"_tampered\"")));
    assertInvalid(() -> verify(responseSigned.replace(" ID=\"_resp\"", "")));

    String emptySignature =
        signed.replace(
            "</saml2p:Response>",
            "<ds:Signature xmlns:ds=\"http://www.w3.org/2000/09/xmldsig#\"/></saml2p:Response>");
    assertInvalid(() -> verify(emptySignature));
  }

  private SamlAssertion verify(String xml) {
    return validator.validate(xml, keys.pem(), ISSUER, SP, ACS, REQUEST_ID, NOW);
  }

  private String signedAssertionOnly() throws Exception {
    return signedAssertion(defaultAssertion());
  }

  private String signedAssertion(String assertionXml) throws Exception {
    Document document = parse(assertionXml);
    sign(document, document.getDocumentElement(), keys.privateKey());
    String xml = serialize(document);
    return xml.substring(xml.indexOf("<saml2:Assertion"));
  }

  private String signedResponse(String assertionXml, boolean signAssertion, boolean signResponse)
      throws Exception {
    Document responseDocument = parse(response(STATUS_OK, ACS, assertionXml));
    if (signAssertion) {
      Element assertion = (Element) responseDocument.getElementsByTagNameNS(A, "Assertion").item(0);
      sign(responseDocument, assertion, keys.privateKey());
    }
    if (signResponse) {
      sign(responseDocument, responseDocument.getDocumentElement(), keys.privateKey());
    }
    return serialize(responseDocument);
  }

  private static void sign(Document document, Element target, PrivateKey key) throws Exception {
    String id = target.getAttribute("ID");
    DOMSignContext context = new DOMSignContext(key, target);
    context.setIdAttributeNS(target, null, "ID");
    XMLSignatureFactory factory = XMLSignatureFactory.getInstance("DOM");
    Transform enveloped = factory.newTransform(Transform.ENVELOPED, (TransformParameterSpec) null);
    Reference reference =
        factory.newReference(
            "#" + id,
            factory.newDigestMethod(DigestMethod.SHA256, null),
            List.of(enveloped),
            null,
            null);
    SignedInfo signedInfo =
        factory.newSignedInfo(
            factory.newCanonicalizationMethod(
                CanonicalizationMethod.INCLUSIVE, (C14NMethodParameterSpec) null),
            factory.newSignatureMethod("http://www.w3.org/2001/04/xmldsig-more#rsa-sha256", null),
            Collections.singletonList(reference));
    factory.newXMLSignature(signedInfo, null).sign(context);
  }

  private static Document parse(String xml) throws Exception {
    DocumentBuilderFactory factory = DocumentBuilderFactory.newInstance();
    factory.setNamespaceAware(true);
    return factory.newDocumentBuilder().parse(new InputSource(new StringReader(xml)));
  }

  private static String serialize(Document document) throws Exception {
    StringWriter writer = new StringWriter();
    TransformerFactory.newInstance()
        .newTransformer()
        .transform(new DOMSource(document), new StreamResult(writer));
    return writer.toString();
  }

  private static void assertInvalid(org.assertj.core.api.ThrowableAssert.ThrowingCallable call) {
    assertThatThrownBy(call)
        .isInstanceOf(AwapException.class)
        .satisfies(
            ex ->
                assertThat(((AwapException) ex).errorCode())
                    .isEqualTo(ErrorCode.SSO_ASSERTION_INVALID));
  }
}
