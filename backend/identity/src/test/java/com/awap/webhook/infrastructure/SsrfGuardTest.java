package com.awap.webhook.infrastructure;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.awap.common.api.AwapException;
import java.net.Inet6Address;
import java.net.InetAddress;
import java.net.UnknownHostException;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.Test;

/** Deterministic SSRF block-list and host-canonicalisation tests with an injected resolver. */
class SsrfGuardTest {

  private static SsrfGuard.Resolver returning(String... ipLiterals) {
    return host -> {
      InetAddress[] addresses = new InetAddress[ipLiterals.length];
      for (int index = 0; index < ipLiterals.length; index++) {
        addresses[index] = InetAddress.getByName(ipLiterals[index]);
      }
      return addresses;
    };
  }

  private static SsrfGuard guardReturning(String... ipLiterals) {
    return new SsrfGuard("", returning(ipLiterals));
  }

  private static void assertBlocked(String url, String address) {
    assertThatThrownBy(() -> guardReturning(address).assertSafe(url))
        .as("%s must be blocked when it resolves to %s", url, address)
        .isInstanceOf(AwapException.class);
  }

  @Test
  void allowsAPublicIpv4AddressAndReturnsThePinnedAddress() throws Exception {
    SsrfGuard.ResolvedTarget target =
        guardReturning("93.184.216.34").resolveAndValidate("http://example.com/hook");

    assertThat(target.address()).isEqualTo(InetAddress.getByName("93.184.216.34"));
    assertThat(target.uri().getHost()).isEqualTo("example.com");
  }

  @Test
  void allowsAPublicIpv6Address() throws Exception {
    String address = "2606:2800:220:1:248:1893:25c8:1946";
    assertThat(guardReturning(address).resolveAndValidate("http://example.com/hook").address())
        .isEqualTo(InetAddress.getByName(address));
  }

  @Test
  void trustedHostSkipsOnlyThePrivateRangeCheck() throws Exception {
    AtomicInteger lookups = new AtomicInteger();
    SsrfGuard guard =
        new SsrfGuard(
            "fake-webhook",
            host -> {
              lookups.incrementAndGet();
              return new InetAddress[] {InetAddress.getByName("10.0.0.5")};
            });

    guard.assertSafe("http://fake-webhook:9099/webhook");
    assertThat(lookups).hasValue(0);

    SsrfGuard.ResolvedTarget target = guard.resolveAndValidate("http://fake-webhook:9099/webhook");
    assertThat(target.address().getHostAddress()).isEqualTo("10.0.0.5");
  }

  @Test
  void blocksEveryPrivateAndMetadataRange() {
    assertBlocked("http://metadata.example/latest", "169.254.169.254");
    assertBlocked("http://v6-metadata.example/latest", "fd00:ec2::254");
    assertBlocked("http://ula.example/", "fd00::1");
    assertBlocked("http://loopback6.example/", "::1");
    assertBlocked("http://linklocal.example/", "fe80::1");
    assertBlocked("http://multicast.example/", "ff02::1");
    assertBlocked("http://nat64.example/", "64:ff9b::7f00:1");
    assertBlocked("http://sixtofour.example/", "2002:7f00:1::");
    assertBlocked("http://mapped.example/", "::ffff:169.254.169.254");
    assertBlocked("http://compat.example/", "::7f00:1");
    assertBlocked("http://any.example/", "0.0.0.0");
  }

  @Test
  void blocksEveryReservedIpv4Range() {
    assertBlocked("http://a.example/", "0.0.0.1");
    assertBlocked("http://b.example/", "10.1.2.3");
    assertBlocked("http://c.example/", "127.0.0.1");
    assertBlocked("http://d.example/", "169.254.1.1");
    assertBlocked("http://e.example/", "172.16.0.1");
    assertBlocked("http://f.example/", "172.31.255.255");
    assertBlocked("http://g.example/", "192.168.1.1");
    assertBlocked("http://h.example/", "100.64.0.1");
    assertBlocked("http://i.example/", "192.0.0.1");
    assertBlocked("http://j.example/", "192.0.2.1");
    assertBlocked("http://k.example/", "192.88.99.1");
    assertBlocked("http://l.example/", "198.18.0.1");
    assertBlocked("http://m.example/", "198.51.100.1");
    assertBlocked("http://n.example/", "203.0.113.1");
    assertBlocked("http://o.example/", "224.0.0.1");
    assertBlocked("http://p.example/", "255.255.255.255");
  }

  @Test
  void rejectsAMixedAnswerWithOneBlockedAddress() {
    assertThatThrownBy(
            () -> guardReturning("93.184.216.34", "10.0.0.5").assertSafe("http://example.com/hook"))
        .isInstanceOf(AwapException.class);
  }

  @Test
  void rejectsAnEmptyOrNullResolverAnswer() {
    assertThatThrownBy(() -> new SsrfGuard("", host -> new InetAddress[0]).assertSafe("http://a/"))
        .isInstanceOf(AwapException.class);
    assertThatThrownBy(() -> new SsrfGuard("", host -> null).assertSafe("http://a/"))
        .isInstanceOf(AwapException.class);
  }

  @Test
  void rejectsAnUnresolvableHost() {
    SsrfGuard guard =
        new SsrfGuard(
            "",
            host -> {
              throw new UnknownHostException(host);
            });

    assertThatThrownBy(() -> guard.assertSafe("http://unresolvable.example/hook"))
        .isInstanceOf(AwapException.class);
  }

  @Test
  void rejectsNonCanonicalNumericHostsWithoutResolvingThem() {
    AtomicInteger lookups = new AtomicInteger();
    SsrfGuard guard =
        new SsrfGuard(
            "",
            host -> {
              lookups.incrementAndGet();
              return returning("93.184.216.34").resolve(host);
            });

    assertThatThrownBy(() -> guard.assertSafe("http://2130706433/"))
        .isInstanceOf(AwapException.class);
    assertThatThrownBy(() -> guard.assertSafe("http://0x7f000001/"))
        .isInstanceOf(AwapException.class);
    assertThatThrownBy(() -> guard.assertSafe("http://0177.0.0.1/"))
        .isInstanceOf(AwapException.class);
    assertThatThrownBy(() -> guard.assertSafe("http://127.0.0.01/"))
        .isInstanceOf(AwapException.class);
    assertThatThrownBy(() -> guard.assertSafe("http://999.1.1.1/"))
        .isInstanceOf(AwapException.class);
    assertThatThrownBy(() -> guard.assertSafe("http://99999999999.1.1.1/"))
        .isInstanceOf(AwapException.class);
    assertThat(lookups).hasValue(0);
  }

  @Test
  void rejectsNonHttpSchemesAndMalformedUrls() {
    SsrfGuard guard = guardReturning("93.184.216.34");
    assertThatThrownBy(() -> guard.assertSafe("file:///etc/passwd"))
        .isInstanceOf(AwapException.class);
    assertThatThrownBy(() -> guard.assertSafe("gopher://example.com/"))
        .isInstanceOf(AwapException.class);
    assertThatThrownBy(() -> guard.assertSafe("example.com/hook"))
        .isInstanceOf(AwapException.class);
    assertThatThrownBy(() -> guard.assertSafe("http:///hook")).isInstanceOf(AwapException.class);
    assertThatThrownBy(() -> guard.assertSafe("http://./hook")).isInstanceOf(AwapException.class);
    assertThatThrownBy(() -> guard.assertSafe("http://[bad")).isInstanceOf(AwapException.class);
  }

  @Test
  void rejectsAnOverlongHost() {
    String host = "a".repeat(254);
    assertThatThrownBy(() -> guardReturning("93.184.216.34").assertSafe("http://" + host + "/"))
        .isInstanceOf(AwapException.class);
  }

  @Test
  void normalisesCaseAndTrailingDotsBeforeResolving() {
    AtomicReference<String> resolved = new AtomicReference<>();
    SsrfGuard guard =
        new SsrfGuard(
            "",
            host -> {
              resolved.set(host);
              return returning("93.184.216.34").resolve(host);
            });

    guard.assertSafe("http://Example.COM./hook");

    assertThat(resolved).hasValue("example.com");
  }

  @Test
  void userinfoCannotChangeTheValidatedHost() {
    AtomicReference<String> resolved = new AtomicReference<>();
    SsrfGuard guard =
        new SsrfGuard(
            "",
            host -> {
              resolved.set(host);
              throw new UnknownHostException(host);
            });

    assertThatThrownBy(() -> guard.resolveAndValidate("http://allowed.example@evil.example/"))
        .isInstanceOf(AwapException.class);
    assertThat(resolved).hasValue("evil.example");
  }

  @Test
  void acceptsAPublicIpv6LiteralWhoseHostIsBracketed() throws Exception {
    String address = "2606:2800:220:1:248:1893:25c8:1946";
    SsrfGuard.ResolvedTarget target =
        guardReturning(address).resolveAndValidate("http://[" + address + "]/hook");

    assertThat(target.address()).isEqualTo(InetAddress.getByName(address));
  }

  @Test
  void canonicalHostCheckRejectsEveryAlternateIpv4Encoding() {
    assertThat(SsrfGuard.isCanonicalHost("1.2.3.4")).isTrue();
    assertThat(SsrfGuard.isCanonicalHost("example.com")).isTrue();
    assertThat(SsrfGuard.isCanonicalHost("::1")).isTrue();
    assertThat(SsrfGuard.isCanonicalHost("2130706433")).isFalse();
    assertThat(SsrfGuard.isCanonicalHost("0x7f000001")).isFalse();
    assertThat(SsrfGuard.isCanonicalHost("01.2.3.4")).isFalse();
    assertThat(SsrfGuard.isCanonicalHost("1.2.3.256")).isFalse();
    assertThat(SsrfGuard.isCanonicalHost("1.2.3.4444")).isFalse();
  }

  @Test
  void blocksIpv6FormsThatEmbedPrivateIpv4Addresses() throws Exception {
    assertBlockedAddress(ipv6(0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0xff, 0xff, 127, 0, 0, 1));
    assertBlockedAddress(ipv6(0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 127, 0, 0, 1));
    assertBlockedAddress(ipv6(0, 0x64, 0xff, 0x9b, 0, 0, 0, 0, 0, 0, 0, 0, 169, 254, 1, 1));
    assertBlockedAddress(ipv6(0x20, 0x02, 10, 0, 0, 1, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0));
    assertBlockedAddress(ipv6(0xfd, 0, 0x0e, 0xc2, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0x02, 0x54));
  }

  @Test
  void allowsANat64AddressOutsideTheBlockedPrefix() throws Exception {
    String address = "64:ff9b:1::1";

    assertThat(guardReturning(address).resolveAndValidate("http://example.com/").address())
        .isEqualTo(InetAddress.getByName(address));
  }

  private static void assertBlockedAddress(InetAddress address) {
    assertThatThrownBy(
            () ->
                new SsrfGuard("", host -> new InetAddress[] {address})
                    .assertSafe("http://example.com/"))
        .isInstanceOf(AwapException.class);
  }

  private static InetAddress ipv6(int... octets) throws UnknownHostException {
    byte[] raw = new byte[16];
    for (int index = 0; index < 16; index++) {
      raw[index] = (byte) octets[index];
    }
    return Inet6Address.getByAddress(null, raw, null);
  }
}
