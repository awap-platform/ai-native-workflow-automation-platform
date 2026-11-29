package com.awap.ai.application;

import com.awap.common.api.AwapException;
import com.awap.common.api.ErrorCode;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.time.Instant;
import java.util.Base64;
import java.util.HexFormat;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Component;

/**
 * Mints and verifies the short-lived actor assertion the backend and the AI layer exchange on the
 * internal tool path (issue #401).
 *
 * <p>The service token proves "this is the AI layer". The actor assertion additionally proves "this
 * request is for tenant X acting as user Y with role Z". The token is {@code
 * v1.<exp>.<nonce>.<signature>} where the signature is HMAC-SHA256 over {@code
 * tenant|user|role|exp|nonce} using a secret that is distinct from the service token.
 *
 * <p>The nonce store is in-process. A multi-replica deployment must back it with Redis (or another
 * shared store); the limitation is documented in {@code docs/ai-and-script-security.md}.
 */
@Component
public class AiActorTokenService {

  private static final String VERSION = "v1";
  private static final long TTL_SECONDS = 60;
  private static final long CLOCK_SKEW_SECONDS = 5;
  private static final long NONCE_RETENTION_SECONDS = 120;
  private static final String HMAC_ALGORITHM = "HmacSHA256";

  private final byte[] secret;
  private final String algorithm;
  private final SecureRandom random = new SecureRandom();
  private final Map<String, Instant> usedNonces = new ConcurrentHashMap<>();

  @Autowired
  public AiActorTokenService(@Value("${awap.ai.actor-secret:}") String secret) {
    this(secret, HMAC_ALGORITHM);
  }

  /** Test seam for the fail-safe path when the JVM does not provide the HMAC algorithm. */
  AiActorTokenService(String secret, String algorithm) {
    this.secret = secret == null ? new byte[0] : secret.getBytes(StandardCharsets.UTF_8);
    this.algorithm = algorithm;
  }

  /** A disabled instance used by unit tests that do not exercise the actor assertion. */
  public static AiActorTokenService disabled() {
    return new AiActorTokenService("");
  }

  public boolean configured() {
    return secret.length > 0;
  }

  public String mint(UUID tenantId, UUID userId, String role) {
    if (!configured()) {
      throw new IllegalStateException("The AI actor assertion is not configured.");
    }
    long expiresAt = Instant.now().getEpochSecond() + TTL_SECONDS;
    String nonce = newNonce();
    String signature = sign(canonical(tenantId, userId, role, expiresAt, nonce));
    return VERSION + "." + expiresAt + "." + nonce + "." + signature;
  }

  /**
   * Verifies signature, expiry, replay and signed-context equality in that order. Any failure is a
   * stable 401/403 before a domain service is touched.
   */
  public void verify(String token, UUID tenantId, UUID userId, String role) {
    verify(token, tenantId, userId, role, "default");
  }

  /**
   * Verifies the assertion for one tool scope. One Copilot turn legitimately uses the same
   * assertion for several tools, so replay protection is bound to the nonce *and* the tool; the
   * same tool cannot be replayed with the same assertion.
   */
  public void verify(String token, UUID tenantId, UUID userId, String role, String scope) {
    if (!configured()) {
      throw new AwapException(
          ErrorCode.UNAUTHORIZED,
          HttpStatus.UNAUTHORIZED,
          "The AI actor assertion is not configured.");
    }
    if (token == null || token.isBlank()) {
      throw new AwapException(
          ErrorCode.UNAUTHORIZED, HttpStatus.UNAUTHORIZED, "The AI actor assertion is required.");
    }
    String[] parts = token.split("\\.", -1);
    if (parts.length != 4 || !VERSION.equals(parts[0])) {
      throw forbidden("The AI actor assertion is malformed.");
    }
    long expiresAt;
    try {
      expiresAt = Long.parseLong(parts[1]);
    } catch (NumberFormatException ex) {
      throw forbidden("The AI actor assertion is malformed.");
    }
    String nonce = parts[2];
    if (nonce.isBlank()) {
      throw forbidden("The AI actor assertion is malformed.");
    }
    long now = Instant.now().getEpochSecond();
    if (expiresAt < now - CLOCK_SKEW_SECONDS) {
      throw forbidden("The AI actor assertion has expired.");
    }
    if (expiresAt > now + TTL_SECONDS + CLOCK_SKEW_SECONDS) {
      throw forbidden("The AI actor assertion is too far in the future.");
    }
    String expected = sign(canonical(tenantId, userId, role, expiresAt, nonce));
    if (!MessageDigest.isEqual(
        expected.getBytes(StandardCharsets.UTF_8), parts[3].getBytes(StandardCharsets.UTF_8))) {
      throw forbidden("The AI actor assertion signature is invalid.");
    }
    Instant expires = Instant.ofEpochSecond(expiresAt + NONCE_RETENTION_SECONDS);
    pruneExpired(now);
    String nonceKey = nonce + ":" + (scope == null || scope.isBlank() ? "default" : scope);
    if (usedNonces.putIfAbsent(nonceKey, expires) != null) {
      throw forbidden("The AI actor assertion was already used.");
    }
  }

  private void pruneExpired(long now) {
    usedNonces.entrySet().removeIf(entry -> entry.getValue().getEpochSecond() < now);
  }

  private String newNonce() {
    byte[] bytes = new byte[16];
    random.nextBytes(bytes);
    return HexFormat.of().formatHex(bytes);
  }

  private static String canonical(
      UUID tenantId, UUID userId, String role, long expiresAt, String nonce) {
    return tenantId + "|" + userId + "|" + role + "|" + expiresAt + "|" + nonce;
  }

  private String sign(String canonical) {
    try {
      Mac mac = Mac.getInstance(algorithm);
      mac.init(new SecretKeySpec(secret, algorithm));
      return Base64.getUrlEncoder()
          .withoutPadding()
          .encodeToString(mac.doFinal(canonical.getBytes(StandardCharsets.UTF_8)));
    } catch (Exception ex) {
      throw new IllegalStateException("Unable to sign the AI actor assertion.", ex);
    }
  }

  private static AwapException forbidden(String detail) {
    return new AwapException(ErrorCode.FORBIDDEN, HttpStatus.FORBIDDEN, detail);
  }
}
