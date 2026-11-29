package com.awap.identity.infrastructure.security;

import java.time.Duration;
import java.util.LinkedHashMap;
import java.util.Map;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.bind.ConstructorBinding;

/**
 * JWT configuration bound from {@code awap.security.jwt}. Multiple {@code kid} entries support
 * zero-downtime rotation; {@code active-kid} selects the signing key (issue #405).
 */
@ConfigurationProperties(prefix = "awap.security.jwt")
public record JwtProperties(
    String secret,
    Duration accessTokenTtl,
    Duration refreshTokenTtl,
    String issuer,
    String audience,
    String activeKid,
    Map<String, String> keys) {

  /** Backwards-compatible constructor used by tests and older configuration. */
  public JwtProperties(String secret, Duration accessTokenTtl, Duration refreshTokenTtl) {
    this(secret, accessTokenTtl, refreshTokenTtl, "awap-identity", "awap-api", "k1", Map.of());
  }

  @ConstructorBinding
  public JwtProperties {
    if (issuer == null || issuer.isBlank()) {
      issuer = "awap-identity";
    }
    if (audience == null || audience.isBlank()) {
      audience = "awap-api";
    }
    if (activeKid == null || activeKid.isBlank()) {
      activeKid = "k1";
    }
    // JWT_SECRET remains the active key for backward compatibility only when the key map is empty
    // (dev/test) or still holds the blank default entry for the active kid. An explicitly
    // configured map that does not contain active-kid is a misconfiguration and must fail.
    Map<String, String> resolved = keys == null ? new LinkedHashMap<>() : new LinkedHashMap<>(keys);
    if (secret != null && !secret.isBlank()) {
      String configured = resolved.get(activeKid);
      boolean onlyBlankDefault =
          resolved.size() == 1
              && resolved.containsKey(activeKid)
              && (configured == null || configured.isBlank());
      if (resolved.isEmpty() || onlyBlankDefault) {
        resolved.put(activeKid, secret);
      }
    }
    keys = Map.copyOf(resolved);
  }
}
