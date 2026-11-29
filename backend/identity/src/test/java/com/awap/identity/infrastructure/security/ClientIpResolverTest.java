package com.awap.identity.infrastructure.security;

import static org.assertj.core.api.Assertions.assertThat;

import org.junit.jupiter.api.Test;
import org.springframework.mock.web.MockHttpServletRequest;

class ClientIpResolverTest {

  private MockHttpServletRequest request(String remote, String forwarded) {
    MockHttpServletRequest request = new MockHttpServletRequest("POST", "/api/v1/auth/login");
    request.setRemoteAddr(remote);
    if (forwarded != null) {
      request.addHeader("X-Forwarded-For", forwarded);
    }
    return request;
  }

  @Test
  void anEmptyTrustListIgnoresTheForwardedHeader() {
    ClientIpResolver resolver = new ClientIpResolver("");

    assertThat(resolver.resolve(request("198.51.100.7", "203.0.113.9"))).isEqualTo("198.51.100.7");
  }

  @Test
  void aTrustedProxyWithoutAForwardedHeaderUsesTheRemoteAddress() {
    ClientIpResolver resolver = new ClientIpResolver("10.0.0.0/8");

    assertThat(resolver.resolve(request("10.0.0.5", null))).isEqualTo("10.0.0.5");
    assertThat(resolver.resolve(request("10.0.0.5", "   "))).isEqualTo("10.0.0.5");
  }

  @Test
  void walksTheForwardedChainRightToLeftFromATrustedProxy() {
    ClientIpResolver resolver = new ClientIpResolver("10.0.0.0/8, 192.168.0.0/16");

    assertThat(resolver.resolve(request("10.0.0.5", "203.0.113.9, 192.168.1.1")))
        .isEqualTo("203.0.113.9");
  }

  @Test
  void aDirectClientBehindNoProxyUsesTheRemoteAddress() {
    ClientIpResolver resolver = new ClientIpResolver("");

    assertThat(resolver.resolve(request("203.0.113.9", null))).isEqualTo("203.0.113.9");
  }

  @Test
  void malformedForwardedValuesFallBackToTheRemoteAddress() {
    ClientIpResolver resolver = new ClientIpResolver("10.0.0.0/8");

    assertThat(resolver.resolve(request("10.0.0.5", " ,, not-an-ip "))).isEqualTo("10.0.0.5");
    assertThat(resolver.resolve(request("10.0.0.5", "x".repeat(300)))).isEqualTo("10.0.0.5");
  }

  @Test
  void ipv6AddressesAreNormalisedToASlash64Key() {
    assertThat(ClientIpResolver.normalize("2001:db8:abcd:12::1"))
        .isEqualTo("2001:db8:abcd:12:0:0:0:0/64");
    assertThat(ClientIpResolver.normalize("203.0.113.9")).isEqualTo("203.0.113.9");
    assertThat(ClientIpResolver.normalize("not-an-ip")).isEqualTo("not-an-ip");
  }

  @Test
  void trustedProxyMatchingSupportsIpv4AndIpv6Cidrs() {
    ClientIpResolver resolver = new ClientIpResolver("10.0.0.0/8, 2001:db8::/32");

    assertThat(resolver.resolve(request("10.1.2.3", "198.51.100.1"))).isEqualTo("198.51.100.1");
    assertThat(resolver.resolve(request("2001:db8::5", "198.51.100.2"))).isEqualTo("198.51.100.2");
  }
}
