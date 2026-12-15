package com.awap.identity.infrastructure;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.awap.common.api.AwapException;
import com.awap.common.api.ErrorCode;
import com.awap.identity.testsupport.TestCertificates;
import com.nimbusds.jose.JWSAlgorithm;
import com.nimbusds.jose.JWSHeader;
import com.nimbusds.jose.crypto.RSASSASigner;
import com.nimbusds.jwt.JWTClaimsSet;
import com.nimbusds.jwt.SignedJWT;
import com.sun.net.httpserver.HttpServer;
import java.io.IOException;
import java.math.BigInteger;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.security.KeyPairGenerator;
import java.security.interfaces.RSAPublicKey;
import java.time.Instant;
import java.util.Base64;
import java.util.Date;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.security.oauth2.jwt.Jwt;

class OidcIdTokenVerifierTest {

  private static final String ISSUER = "https://idp.example.test";
  private static final String CLIENT_ID = "awap-client";

  private final OidcIdTokenVerifier verifier = new OidcIdTokenVerifier();
  private final TestCertificates.KeyMaterial keyMaterial = TestCertificates.selfSigned();
  private HttpServer server;
  private String jwksUri;

  @BeforeEach
  void startJwks() throws IOException {
    RSAPublicKey publicKey = (RSAPublicKey) keyMaterial.certificate().getPublicKey();
    String n = base64Url(unsigned(publicKey.getModulus()));
    String e = base64Url(unsigned(publicKey.getPublicExponent()));
    String jwks =
        "{\"keys\":[{\"kty\":\"RSA\",\"kid\":\"test-key\",\"use\":\"sig\",\"alg\":\"RS256\",\"n\":\""
            + n
            + "\",\"e\":\""
            + e
            + "\"}]}";
    server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
    server.createContext(
        "/jwks",
        exchange -> {
          byte[] body = jwks.getBytes(StandardCharsets.UTF_8);
          exchange.getResponseHeaders().add("Content-Type", "application/json");
          exchange.sendResponseHeaders(200, body.length);
          exchange.getResponseBody().write(body);
          exchange.close();
        });
    server.start();
    jwksUri = "http://127.0.0.1:" + server.getAddress().getPort() + "/jwks";
  }

  @AfterEach
  void stopJwks() {
    server.stop(0);
  }

  @Test
  void acceptsAValidIdTokenAndExposesItsClaims() throws Exception {
    String token = token("nonce-1", CLIENT_ID, ISSUER, Instant.now().plusSeconds(300));

    Jwt jwt = verifier.verify(jwksUri, ISSUER, CLIENT_ID, "nonce-1", token);

    assertThat(jwt.getSubject()).isEqualTo("subject-1");
    assertThat(jwt.getClaimAsString("email")).isEqualTo("ada@example.test");
  }

  @Test
  void rejectsANonceMismatchOrMissingNonce() throws Exception {
    String token = token("nonce-1", CLIENT_ID, ISSUER, Instant.now().plusSeconds(300));
    assertInvalid(() -> verifier.verify(jwksUri, ISSUER, CLIENT_ID, "nonce-2", token));
    assertInvalid(() -> verifier.verify(jwksUri, ISSUER, CLIENT_ID, null, token));

    String noNonce =
        signed(
            new JWTClaimsSet.Builder()
                .issuer(ISSUER)
                .subject("subject-1")
                .audience(CLIENT_ID)
                .expirationTime(Date.from(Instant.now().plusSeconds(300)))
                .build());
    assertInvalid(() -> verifier.verify(jwksUri, ISSUER, CLIENT_ID, "nonce-1", noNonce));
  }

  @Test
  void rejectsWrongAudienceWrongIssuerAndExpiredTokens() throws Exception {
    assertInvalid(
        () ->
            verifier.verify(
                jwksUri,
                ISSUER,
                CLIENT_ID,
                "nonce-1",
                token("nonce-1", "other-client", ISSUER, Instant.now().plusSeconds(300))));
    assertInvalid(
        () ->
            verifier.verify(
                jwksUri,
                ISSUER,
                CLIENT_ID,
                "nonce-1",
                token(
                    "nonce-1", CLIENT_ID, "https://evil.example", Instant.now().plusSeconds(300))));
    assertInvalid(
        () ->
            verifier.verify(
                jwksUri,
                ISSUER,
                CLIENT_ID,
                "nonce-1",
                token("nonce-1", CLIENT_ID, ISSUER, Instant.now().minusSeconds(3600))));
  }

  @Test
  void rejectsMalformedTokensWrongKeysAndInvalidJwksUris() throws Exception {
    assertInvalid(() -> verifier.verify(jwksUri, ISSUER, CLIENT_ID, "nonce-1", "not-a-jwt"));
    assertInvalid(
        () ->
            verifier.verify(
                "http://[bad",
                ISSUER,
                CLIENT_ID,
                "nonce-1",
                token("n", CLIENT_ID, ISSUER, Instant.now().plusSeconds(60))));
    assertInvalid(() -> verifier.verify(null, ISSUER, CLIENT_ID, "nonce-1", "not-a-jwt"));
    assertInvalid(() -> verifier.verify(" ", ISSUER, CLIENT_ID, "nonce-1", "not-a-jwt"));

    KeyPairGenerator generator = KeyPairGenerator.getInstance("RSA");
    generator.initialize(2048);
    var other = generator.generateKeyPair();
    SignedJWT jwt =
        new SignedJWT(
            new JWSHeader.Builder(JWSAlgorithm.RS256).keyID("test-key").build(),
            new JWTClaimsSet.Builder()
                .issuer(ISSUER)
                .subject("subject-1")
                .audience(CLIENT_ID)
                .claim("nonce", "nonce-1")
                .expirationTime(Date.from(Instant.now().plusSeconds(300)))
                .build());
    jwt.sign(new RSASSASigner(other.getPrivate()));
    assertInvalid(() -> verifier.verify(jwksUri, ISSUER, CLIENT_ID, "nonce-1", jwt.serialize()));
  }

  @Test
  void rejectsAnAudienceListThatDoesNotContainTheClient() throws Exception {
    String token =
        signed(
            new JWTClaimsSet.Builder()
                .issuer(ISSUER)
                .subject("subject-1")
                .audience(java.util.List.of("one", "two"))
                .claim("nonce", "nonce-1")
                .expirationTime(Date.from(Instant.now().plusSeconds(300)))
                .build());
    assertInvalid(() -> verifier.verify(jwksUri, ISSUER, CLIENT_ID, "nonce-1", token));
  }

  private String token(String nonce, String audience, String issuer, Instant expiry)
      throws Exception {
    return signed(
        new JWTClaimsSet.Builder()
            .issuer(issuer)
            .subject("subject-1")
            .audience(audience)
            .claim("nonce", nonce)
            .claim("email", "ada@example.test")
            .expirationTime(Date.from(expiry))
            .issueTime(new Date())
            .build());
  }

  private String signed(JWTClaimsSet claims) throws Exception {
    SignedJWT jwt =
        new SignedJWT(new JWSHeader.Builder(JWSAlgorithm.RS256).keyID("test-key").build(), claims);
    jwt.sign(new RSASSASigner(keyMaterial.privateKey()));
    return jwt.serialize();
  }

  private static byte[] unsigned(BigInteger value) {
    byte[] bytes = value.toByteArray();
    if (bytes.length > 1 && bytes[0] == 0) {
      byte[] trimmed = new byte[bytes.length - 1];
      System.arraycopy(bytes, 1, trimmed, 0, trimmed.length);
      return trimmed;
    }
    return bytes;
  }

  private static String base64Url(byte[] value) {
    return Base64.getUrlEncoder().withoutPadding().encodeToString(value);
  }

  private static void assertInvalid(org.assertj.core.api.ThrowableAssert.ThrowingCallable call) {
    assertThatThrownBy(call)
        .isInstanceOf(AwapException.class)
        .satisfies(
            ex ->
                assertThat(((AwapException) ex).errorCode())
                    .isEqualTo(ErrorCode.SSO_TOKEN_INVALID));
  }
}
