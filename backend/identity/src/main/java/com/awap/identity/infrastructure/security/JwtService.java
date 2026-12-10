package com.awap.identity.infrastructure.security;

import com.awap.identity.domain.Role;
import io.jsonwebtoken.Claims;
import io.jsonwebtoken.Jwts;
import io.jsonwebtoken.security.Keys;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.Date;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.UUID;
import javax.crypto.SecretKey;
import org.springframework.stereotype.Service;

/**
 * Issues and verifies JSON Web Tokens using JJWT 0.12.x.
 *
 * <p>Access tokens carry {@code iss}, {@code aud}, {@code jti}, {@code nbf}, {@code iat} and {@code
 * exp}. The signing key is selected by the {@code kid} header; unknown kids are rejected instead of
 * falling back to the active key (issue #405).
 */
@Service
public class JwtService {

  private static final int MINIMUM_KEY_BYTES = 32;
  private static final long CLOCK_SKEW_SECONDS = 30;

  private final JwtProperties properties;
  private final Map<String, SecretKey> keys;
  private final SecretKey activeKey;
  private final String activeKid;

  public JwtService(JwtProperties properties) {
    this.properties = properties;
    this.activeKid = properties.activeKid();
    Map<String, SecretKey> configured = new LinkedHashMap<>();
    for (Map.Entry<String, String> entry : properties.keys().entrySet()) {
      String value = entry.getValue();
      if (value == null || value.isBlank()) {
        throw new IllegalStateException("JWT key '" + entry.getKey() + "' must not be blank.");
      }
      byte[] bytes = value.getBytes(StandardCharsets.UTF_8);
      if (bytes.length < MINIMUM_KEY_BYTES) {
        throw new IllegalStateException(
            "JWT key '" + entry.getKey() + "' must be at least " + MINIMUM_KEY_BYTES + " bytes.");
      }
      configured.put(entry.getKey(), Keys.hmacShaKeyFor(bytes));
    }
    if (!configured.containsKey(activeKid)) {
      throw new IllegalStateException(
          "awap.security.jwt.active-kid '"
              + activeKid
              + "' is not present in awap.security.jwt.keys.");
    }
    this.keys = Map.copyOf(configured);
    this.activeKey = configured.get(activeKid);
  }

  public String generateAccessToken(UUID userId, UUID tenantId, String email, Role role) {
    return issueAccessToken(userId, tenantId, email, role).token();
  }

  /**
   * Issues an access token together with the claims a caller needs to revoke it later (issue 523):
   * the {@code jti} and the exact expiry, which is also the denylist TTL. Parsing our own token to
   * learn them would be a signature verification per login for no benefit.
   */
  public IssuedAccessToken issueAccessToken(UUID userId, UUID tenantId, String email, Role role) {
    Instant now = Instant.now();
    // The token serialises `exp` in whole seconds; truncating here keeps the value the denylist
    // uses identical to the value the filter enforces.
    Instant expiresAt = now.plus(properties.accessTokenTtl()).truncatedTo(ChronoUnit.SECONDS);
    String jti = UUID.randomUUID().toString();
    String token =
        Jwts.builder()
            .subject(userId.toString())
            .issuer(properties.issuer())
            .audience()
            .add(properties.audience())
            .and()
            .id(jti)
            .notBefore(Date.from(now.minusSeconds(5)))
            .issuedAt(Date.from(now))
            .expiration(Date.from(expiresAt))
            .claim("tenantId", tenantId.toString())
            .claim("email", email)
            .claim("role", role.name())
            .header()
            .keyId(activeKid)
            .and()
            .signWith(activeKey, Jwts.SIG.HS256)
            .compact();
    return new IssuedAccessToken(token, UUID.fromString(jti), expiresAt);
  }

  public Claims parse(String token) {
    return Jwts.parser()
        .keyLocator(
            header -> {
              Object kidValue = header.get("kid");
              String kid = kidValue == null ? null : kidValue.toString();
              SecretKey key = kid == null ? null : keys.get(kid);
              if (key == null) {
                throw new IllegalArgumentException("Unknown JWT key id.");
              }
              return key;
            })
        .requireIssuer(properties.issuer())
        .requireAudience(properties.audience())
        .clockSkewSeconds(CLOCK_SKEW_SECONDS)
        .build()
        .parseSignedClaims(token)
        .getPayload();
  }

  public java.time.Duration accessTokenTtl() {
    return properties.accessTokenTtl();
  }

  public java.time.Duration refreshTokenTtl() {
    return properties.refreshTokenTtl();
  }

  public String activeKid() {
    return activeKid;
  }

  /** An access token plus the claims needed to revoke it later. */
  public record IssuedAccessToken(String token, UUID jti, Instant expiresAt) {}
}
