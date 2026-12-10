package com.awap.identity.infrastructure.security;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import com.awap.identity.domain.Role;
import io.jsonwebtoken.Jwts;
import io.jsonwebtoken.security.Keys;
import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import jakarta.servlet.FilterChain;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.util.Date;
import java.util.UUID;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.security.core.context.SecurityContextHolder;

class JwtAuthenticationFilterTest {

  private static final String SECRET = "test-secret-0123456789abcdef0123456789abcdef";

  private final JwtService jwtService =
      new JwtService(new JwtProperties(SECRET, Duration.ofMinutes(15), Duration.ofDays(7)));
  private final SimpleMeterRegistry registry = new SimpleMeterRegistry();
  private final JwtDeniedMetrics metrics = new JwtDeniedMetrics(registry);

  @AfterEach
  void clear() {
    SecurityContextHolder.clearContext();
    TenantContext.clear();
  }

  private JwtAuthenticationFilter filter(JwtDenylist denylist) {
    return new JwtAuthenticationFilter(jwtService, denylist, metrics);
  }

  private void filter(String token, JwtAuthenticationFilter filter) throws Exception {
    MockHttpServletRequest request = new MockHttpServletRequest("GET", "/api/v1/tasks");
    request.addHeader("Authorization", "Bearer " + token);
    filter.doFilter(request, new MockHttpServletResponse(), mock(FilterChain.class));
  }

  private double denylisted(String outcome) {
    return registry.get(JwtDeniedMetrics.DENYLIST_METRIC).tag("outcome", outcome).counter().count();
  }

  private double denied(String reason) {
    Counter counter = registry.get(JwtDeniedMetrics.METRIC).tag("reason", reason).counter();
    return counter == null ? 0.0 : counter.count();
  }

  private String token(String subject) {
    return Jwts.builder()
        .subject(subject)
        .issuer("awap-identity")
        .audience()
        .add("awap-api")
        .and()
        .id(UUID.randomUUID().toString())
        .expiration(Date.from(Instant.now().plusSeconds(300)))
        .header()
        .keyId("k1")
        .and()
        .signWith(Keys.hmacShaKeyFor(SECRET.getBytes(StandardCharsets.UTF_8)), Jwts.SIG.HS256)
        .compact();
  }

  @Test
  void aValidTokenPopulatesTheSecurityAndTenantContexts() throws Exception {
    JwtDenylist denylist = mock(JwtDenylist.class);
    when(denylist.check(any())).thenReturn(JwtDenylist.Lookup.ALLOWED);
    UUID tenant = UUID.randomUUID();
    UUID user = UUID.randomUUID();
    String token = jwtService.generateAccessToken(user, tenant, "a@b.c", Role.TENANT_ADMIN);
    MockHttpServletRequest request = new MockHttpServletRequest("GET", "/api/v1/tasks");
    request.addHeader("Authorization", "Bearer " + token);
    java.util.concurrent.atomic.AtomicReference<TenantContext.Context> duringChain =
        new java.util.concurrent.atomic.AtomicReference<>();
    FilterChain chain = (req, res) -> duringChain.set(TenantContext.current().orElse(null));

    filter(denylist).doFilter(request, new MockHttpServletResponse(), chain);

    assertThat(SecurityContextHolder.getContext().getAuthentication()).isNotNull();
    assertThat(duringChain.get()).isNotNull();
    assertThat(duringChain.get().tenantId()).isEqualTo(tenant);
    assertThat(registry.find(JwtDeniedMetrics.METRIC).counters()).isEmpty();
  }

  @Test
  void aRevokedJtiNeverAuthenticatesAndIsCounted() throws Exception {
    JwtDenylist denylist = mock(JwtDenylist.class);
    String token =
        jwtService.generateAccessToken(
            UUID.randomUUID(), UUID.randomUUID(), "a@b.c", Role.EMPLOYEE);
    when(denylist.check(any())).thenReturn(JwtDenylist.Lookup.DENIED);

    filter(token, filter(denylist));

    assertThat(SecurityContextHolder.getContext().getAuthentication()).isNull();
    assertThat(TenantContext.current()).isEmpty();
    assertThat(denied("revoked")).isEqualTo(1.0);
    assertThat(denylisted("denied")).isEqualTo(1.0);
  }

  @Test
  void anUnavailableDenylistFailsClosedAndIsCounted() throws Exception {
    JwtDenylist denylist = mock(JwtDenylist.class);
    String token =
        jwtService.generateAccessToken(
            UUID.randomUUID(), UUID.randomUUID(), "a@b.c", Role.EMPLOYEE);
    when(denylist.check(any())).thenReturn(JwtDenylist.Lookup.UNAVAILABLE);

    filter(token, filter(denylist));

    assertThat(SecurityContextHolder.getContext().getAuthentication()).isNull();
    assertThat(denied("denylist_unavailable")).isEqualTo(1.0);
    assertThat(denylisted("unavailable")).isEqualTo(1.0);
  }

  @Test
  void aDenialIsStillEnforcedWithoutAMeterRegistry() throws Exception {
    JwtDenylist denylist = mock(JwtDenylist.class);
    String token =
        jwtService.generateAccessToken(
            UUID.randomUUID(), UUID.randomUUID(), "a@b.c", Role.EMPLOYEE);
    when(denylist.check(any())).thenReturn(JwtDenylist.Lookup.DENIED);

    filter(token, new JwtAuthenticationFilter(jwtService, denylist));

    assertThat(SecurityContextHolder.getContext().getAuthentication()).isNull();
  }

  @Test
  void anExpiredTokenIsRejectedAndCounted() throws Exception {
    JwtDenylist denylist = mock(JwtDenylist.class);
    when(denylist.check(any())).thenReturn(JwtDenylist.Lookup.ALLOWED);
    String expired =
        Jwts.builder()
            .subject(UUID.randomUUID().toString())
            .issuer("awap-identity")
            .audience()
            .add("awap-api")
            .and()
            .id(UUID.randomUUID().toString())
            .expiration(Date.from(Instant.now().minusSeconds(300)))
            .header()
            .keyId("k1")
            .and()
            .signWith(Keys.hmacShaKeyFor(SECRET.getBytes(StandardCharsets.UTF_8)), Jwts.SIG.HS256)
            .compact();

    filter(expired, filter(denylist));

    assertThat(SecurityContextHolder.getContext().getAuthentication()).isNull();
    assertThat(denied("expired")).isEqualTo(1.0);
  }

  @Test
  void aWrongAudienceIsRejectedAndCounted() throws Exception {
    JwtDenylist denylist = mock(JwtDenylist.class);
    when(denylist.check(any())).thenReturn(JwtDenylist.Lookup.ALLOWED);
    String wrongAudience =
        Jwts.builder()
            .subject(UUID.randomUUID().toString())
            .issuer("awap-identity")
            .audience()
            .add("another-api")
            .and()
            .id(UUID.randomUUID().toString())
            .expiration(Date.from(Instant.now().plusSeconds(300)))
            .header()
            .keyId("k1")
            .and()
            .signWith(Keys.hmacShaKeyFor(SECRET.getBytes(StandardCharsets.UTF_8)), Jwts.SIG.HS256)
            .compact();

    filter(wrongAudience, filter(denylist));

    assertThat(denied("bad_audience")).isEqualTo(1.0);
  }

  @Test
  void anUnknownKidIsRejectedAndCounted() throws Exception {
    JwtDenylist denylist = mock(JwtDenylist.class);
    when(denylist.check(any())).thenReturn(JwtDenylist.Lookup.ALLOWED);
    String unknownKid =
        Jwts.builder()
            .subject(UUID.randomUUID().toString())
            .issuer("awap-identity")
            .audience()
            .add("awap-api")
            .and()
            .id(UUID.randomUUID().toString())
            .expiration(Date.from(Instant.now().plusSeconds(300)))
            .header()
            .keyId("k9")
            .and()
            .signWith(Keys.hmacShaKeyFor(SECRET.getBytes(StandardCharsets.UTF_8)), Jwts.SIG.HS256)
            .compact();

    filter(unknownKid, filter(denylist));

    assertThat(denied("unknown_kid")).isEqualTo(1.0);
  }

  @Test
  void aMalformedTokenIsRejectedAndCounted() throws Exception {
    JwtDenylist denylist = mock(JwtDenylist.class);
    when(denylist.check(any())).thenReturn(JwtDenylist.Lookup.ALLOWED);

    filter("definitely-not-a-jwt", filter(denylist));

    assertThat(SecurityContextHolder.getContext().getAuthentication()).isNull();
    assertThat(denied("malformed")).isEqualTo(1.0);
  }

  @Test
  void aNonUuidSubjectIsRejectedAndCountedAsInvalid() throws Exception {
    JwtDenylist denylist = mock(JwtDenylist.class);
    when(denylist.check(any())).thenReturn(JwtDenylist.Lookup.ALLOWED);

    filter(token("not-a-uuid"), filter(denylist));

    assertThat(SecurityContextHolder.getContext().getAuthentication()).isNull();
    assertThat(denied("invalid")).isEqualTo(1.0);
  }

  @Test
  void aTokenWithoutATenantClaimIsRejectedNotCrashed() throws Exception {
    JwtDenylist denylist = mock(JwtDenylist.class);
    when(denylist.check(any())).thenReturn(JwtDenylist.Lookup.ALLOWED);

    filter(token(UUID.randomUUID().toString()), filter(denylist));

    assertThat(SecurityContextHolder.getContext().getAuthentication()).isNull();
    assertThat(denied("invalid")).isEqualTo(1.0);
  }
}
