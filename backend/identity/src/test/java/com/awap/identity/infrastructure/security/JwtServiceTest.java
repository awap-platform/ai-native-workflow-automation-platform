package com.awap.identity.infrastructure.security;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.awap.identity.domain.Role;
import io.jsonwebtoken.Claims;
import io.jsonwebtoken.Jwts;
import io.jsonwebtoken.security.Keys;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.util.Date;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.Test;

class JwtServiceTest {

  private static final String SECRET = "test-secret-0123456789abcdef0123456789abcdef";

  private JwtProperties properties() {
    return new JwtProperties(
        SECRET,
        Duration.ofMinutes(15),
        Duration.ofDays(7),
        "awap-identity",
        "awap-api",
        "k1",
        Map.of("k1", SECRET));
  }

  @Test
  void generateAndParseAccessTokenRoundTrip() {
    JwtService service = new JwtService(properties());
    UUID userId = UUID.randomUUID();
    UUID tenantId = UUID.randomUUID();
    Instant before = Instant.now();

    String token = service.generateAccessToken(userId, tenantId, "admin@acme.com", Role.EMPLOYEE);
    Claims claims = service.parse(token);

    assertThat(claims.getSubject()).isEqualTo(userId.toString());
    assertThat(claims.get("tenantId", String.class)).isEqualTo(tenantId.toString());
    assertThat(claims.get("role", String.class)).isEqualTo("EMPLOYEE");
    assertThat(claims.get("email", String.class)).isEqualTo("admin@acme.com");
    assertThat(claims.getIssuer()).isEqualTo("awap-identity");
    assertThat(claims.getAudience()).contains("awap-api");
    assertThat(claims.getId()).isNotBlank();
    assertThat(claims.getNotBefore()).isNotNull();
    assertThat(claims.getIssuedAt()).isAfterOrEqualTo(Date.from(before.minusSeconds(2)));
    assertThat(claims.getExpiration()).isAfter(new Date());
    assertThat(service.activeKid()).isEqualTo("k1");
  }

  @Test
  void theIssuedAccessTokenCarriesItsJtiAndExactExpiry() {
    JwtService service = new JwtService(properties());

    JwtService.IssuedAccessToken issued =
        service.issueAccessToken(UUID.randomUUID(), UUID.randomUUID(), "a@b.c", Role.EMPLOYEE);

    Claims claims = service.parse(issued.token());
    // The jti the rotation family stores must be the jti the filter will check.
    assertThat(claims.getId()).isEqualTo(issued.jti().toString());
    assertThat(claims.getExpiration().toInstant()).isEqualTo(issued.expiresAt());
    // The expiry is the denylist TTL, so it has to match the configured lifetime.
    assertThat(issued.expiresAt())
        .isAfter(Instant.now().plus(service.accessTokenTtl()).minusSeconds(5));
  }

  @Test
  void aTokenWithTheWrongAudienceIsRejected() {
    JwtService service = new JwtService(properties());
    String token =
        Jwts.builder()
            .subject(UUID.randomUUID().toString())
            .issuer("awap-identity")
            .audience()
            .add("another-api")
            .and()
            .header()
            .keyId("k1")
            .and()
            .signWith(Keys.hmacShaKeyFor(SECRET.getBytes(StandardCharsets.UTF_8)), Jwts.SIG.HS256)
            .compact();

    assertThatThrownBy(() -> service.parse(token)).isInstanceOf(RuntimeException.class);
  }

  @Test
  void aTokenWithAnUnknownKidIsRejectedWithoutFallingBack() {
    JwtService service = new JwtService(properties());
    String token =
        Jwts.builder()
            .subject(UUID.randomUUID().toString())
            .issuer("awap-identity")
            .audience()
            .add("awap-api")
            .and()
            .header()
            .keyId("k9")
            .and()
            .signWith(Keys.hmacShaKeyFor(SECRET.getBytes(StandardCharsets.UTF_8)), Jwts.SIG.HS256)
            .compact();

    assertThatThrownBy(() -> service.parse(token)).hasMessageContaining("Unknown JWT key id");
  }

  @Test
  void anUnsecuredTokenIsRejected() {
    JwtService service = new JwtService(properties());
    String token =
        Jwts.builder()
            .subject(UUID.randomUUID().toString())
            .issuer("awap-identity")
            .audience()
            .add("awap-api")
            .and()
            .compact();

    assertThatThrownBy(() -> service.parse(token)).isInstanceOf(RuntimeException.class);
  }

  @Test
  void aTokenSignedWithAConfiguredPreviousKidStillVerifies() {
    String oldSecret = "old-secret-0123456789abcdef0123456789abcdef";
    JwtProperties properties =
        new JwtProperties(
            SECRET,
            Duration.ofMinutes(15),
            Duration.ofDays(7),
            "awap-identity",
            "awap-api",
            "k2",
            Map.of("k1", oldSecret, "k2", SECRET));
    JwtService service = new JwtService(properties);
    String token =
        Jwts.builder()
            .subject(UUID.randomUUID().toString())
            .issuer("awap-identity")
            .audience()
            .add("awap-api")
            .and()
            .header()
            .keyId("k1")
            .and()
            .signWith(
                Keys.hmacShaKeyFor(oldSecret.getBytes(StandardCharsets.UTF_8)), Jwts.SIG.HS256)
            .compact();

    assertThat(service.parse(token).getIssuer()).isEqualTo("awap-identity");
  }

  @Test
  void startupRejectsBlankKeys() {
    JwtProperties blank =
        new JwtProperties(
            null,
            Duration.ofMinutes(15),
            Duration.ofDays(7),
            "awap-identity",
            "awap-api",
            "k1",
            Map.of("k1", "   "));
    assertThatThrownBy(() -> new JwtService(blank))
        .isInstanceOf(IllegalStateException.class)
        .hasMessageContaining("must not be blank");
  }

  @Test
  void aBlankDefaultKeyFallsBackToTheLegacySecret() {
    JwtProperties properties =
        new JwtProperties(
            SECRET,
            Duration.ofMinutes(15),
            Duration.ofDays(7),
            "awap-identity",
            "awap-api",
            "k1",
            Map.of("k1", ""));
    JwtService service = new JwtService(properties);

    String token =
        service.generateAccessToken(UUID.randomUUID(), UUID.randomUUID(), "a@b.c", Role.EMPLOYEE);

    assertThat(service.parse(token).getIssuer()).isEqualTo("awap-identity");
    assertThat(service.activeKid()).isEqualTo("k1");
  }

  @Test
  void startupRejectsWeakOrMissingKeys() {
    JwtProperties weak =
        new JwtProperties(
            "short",
            Duration.ofMinutes(15),
            Duration.ofDays(7),
            "awap-identity",
            "awap-api",
            "k1",
            Map.of("k1", "short"));
    assertThatThrownBy(() -> new JwtService(weak))
        .isInstanceOf(IllegalStateException.class)
        .hasMessageContaining("at least 32 bytes");

    JwtProperties missingKid =
        new JwtProperties(
            SECRET,
            Duration.ofMinutes(15),
            Duration.ofDays(7),
            "awap-identity",
            "awap-api",
            "k9",
            Map.of("k1", SECRET));
    assertThatThrownBy(() -> new JwtService(missingKid))
        .isInstanceOf(IllegalStateException.class)
        .hasMessageContaining("active-kid");
  }
}
