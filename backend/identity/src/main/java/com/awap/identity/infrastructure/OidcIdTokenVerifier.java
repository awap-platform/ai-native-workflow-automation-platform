package com.awap.identity.infrastructure;

import com.awap.common.api.AwapException;
import com.awap.common.api.ErrorCode;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.List;
import org.springframework.http.HttpStatus;
import org.springframework.security.oauth2.core.DelegatingOAuth2TokenValidator;
import org.springframework.security.oauth2.core.OAuth2Error;
import org.springframework.security.oauth2.core.OAuth2TokenValidator;
import org.springframework.security.oauth2.core.OAuth2TokenValidatorResult;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.security.oauth2.jwt.JwtException;
import org.springframework.security.oauth2.jwt.JwtValidators;
import org.springframework.security.oauth2.jwt.NimbusJwtDecoder;
import org.springframework.stereotype.Component;

/**
 * Verifies an OIDC ID token: JWKS signature, issuer and expiry (with clock skew), audience and the
 * per-request nonce. Any verification failure is reported as {@code AWAP-IDN-0022}.
 */
@Component
public class OidcIdTokenVerifier {

  public Jwt verify(
      String jwksUri, String issuer, String clientId, String expectedNonce, String idToken) {
    NimbusJwtDecoder decoder;
    try {
      decoder = NimbusJwtDecoder.withJwkSetUri(jwksUri).build();
    } catch (IllegalArgumentException ex) {
      throw invalid();
    }
    OAuth2TokenValidator<Jwt> validator =
        new DelegatingOAuth2TokenValidator<>(
            JwtValidators.createDefaultWithIssuer(issuer),
            audienceValidator(clientId),
            nonceValidator(expectedNonce));
    decoder.setJwtValidator(validator);
    try {
      return decoder.decode(idToken);
    } catch (JwtException | IllegalArgumentException ex) {
      throw invalid();
    }
  }

  private static OAuth2TokenValidator<Jwt> audienceValidator(String clientId) {
    return jwt -> {
      List<String> audience = jwt.getAudience();
      if (audience != null && audience.contains(clientId)) {
        return OAuth2TokenValidatorResult.success();
      }
      return OAuth2TokenValidatorResult.failure(
          new OAuth2Error("invalid_token", "The ID token audience is not this client.", null));
    };
  }

  private static OAuth2TokenValidator<Jwt> nonceValidator(String expectedNonce) {
    return jwt -> {
      String nonce = jwt.getClaimAsString("nonce");
      if (constantTimeEquals(expectedNonce, nonce)) {
        return OAuth2TokenValidatorResult.success();
      }
      return OAuth2TokenValidatorResult.failure(
          new OAuth2Error("invalid_token", "The ID token nonce does not match.", null));
    };
  }

  private static boolean constantTimeEquals(String expected, String actual) {
    if (expected == null || actual == null) {
      return false;
    }
    return MessageDigest.isEqual(
        expected.getBytes(StandardCharsets.UTF_8), actual.getBytes(StandardCharsets.UTF_8));
  }

  private static AwapException invalid() {
    return new AwapException(
        ErrorCode.SSO_TOKEN_INVALID,
        HttpStatus.UNAUTHORIZED,
        "The identity provider token is invalid.");
  }
}
