package com.awap.webhook.infrastructure;

import com.awap.common.api.AwapException;
import com.awap.common.api.ErrorCode;
import java.net.Inet6Address;
import java.net.InetAddress;
import java.net.URI;
import java.net.UnknownHostException;
import java.util.Arrays;
import java.util.Locale;
import java.util.Set;
import java.util.stream.Collectors;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Component;

/**
 * Blocks webhook targets that resolve to loopback, link-local, private, metadata or other
 * non-routable addresses (SSRF protection).
 *
 * <p>The guard resolves the host exactly once and returns the validated address so the caller can
 * connect to that address instead of letting the HTTP stack resolve the hostname again (defeats DNS
 * rebinding / TOCTOU). The block list follows RFC 6890 and covers the IPv6 unique-local,
 * link-local, multicast, NAT64 and 6to4 ranges as well as IPv4-embedded forms.
 *
 * <p>The guard is fail-closed: with no configuration every private or loopback target is rejected.
 * A deployment whose receivers legitimately live on a private network can name those hosts in
 * {@code awap.webhook.ssrf.trusted-hosts} (comma separated). Those exact hosts skip only the
 * private-range check; the outbound allowlist, the HMAC signature and the per-attempt re-check
 * still apply.
 */
@Component
public class SsrfGuard {

  private static final int MAX_HOST_LENGTH = 253;

  @FunctionalInterface
  interface Resolver {
    InetAddress[] resolve(String host) throws UnknownHostException;
  }

  /** A URL whose host has been resolved once; callers must connect to {@link #address()}. */
  public record ResolvedTarget(URI uri, InetAddress address) {}

  private final Set<String> trustedHosts;
  private final Resolver resolver;

  @Autowired
  public SsrfGuard(@Value("${awap.webhook.ssrf.trusted-hosts:}") String trustedHosts) {
    this(trustedHosts, InetAddress::getAllByName);
  }

  SsrfGuard(String trustedHosts, Resolver resolver) {
    this.trustedHosts =
        Arrays.stream(trustedHosts.split(","))
            .map(SsrfGuard::normaliseHost)
            .filter(host -> !host.isEmpty())
            .collect(Collectors.toUnmodifiableSet());
    this.resolver = resolver;
  }

  /**
   * Validates a URL for a caller that does not need the pinned address. A trusted host is accepted
   * without resolving it, because the operator has explicitly opted that exact host out of the
   * private-range check.
   */
  public void assertSafe(String url) {
    URI uri = parseAndValidate(url);
    String host = normaliseHost(uri.getHost());
    if (trustedHosts.contains(host)) {
      return;
    }
    InetAddress[] addresses = resolve(host, url);
    for (InetAddress address : addresses) {
      if (isBlocked(address)) {
        throw forbidden(url);
      }
    }
  }

  /**
   * Parses the URL, validates the scheme/host and resolves the host exactly once. Returns the first
   * validated address; a mixed answer (one public, one blocked) is rejected entirely.
   */
  public ResolvedTarget resolveAndValidate(String url) {
    URI uri = parseAndValidate(url);
    String host = normaliseHost(uri.getHost());
    InetAddress[] addresses = resolve(host, url);
    if (!trustedHosts.contains(host)) {
      for (InetAddress address : addresses) {
        if (isBlocked(address)) {
          throw forbidden(url);
        }
      }
    }
    return new ResolvedTarget(uri, addresses[0]);
  }

  /** Parses and validates the scheme/host; the host is still unresolved at this point. */
  private static URI parseAndValidate(String url) {
    URI uri;
    try {
      uri = URI.create(url);
    } catch (IllegalArgumentException ex) {
      throw forbidden(url);
    }
    String scheme = uri.getScheme();
    if (scheme == null || !(scheme.equalsIgnoreCase("http") || scheme.equalsIgnoreCase("https"))) {
      throw forbidden(url);
    }
    String rawHost = uri.getHost();
    if (rawHost == null || rawHost.isBlank()) {
      throw forbidden(url);
    }
    String host = normaliseHost(rawHost);
    if (host.isEmpty() || host.length() > MAX_HOST_LENGTH || !isCanonicalHost(host)) {
      throw forbidden(url);
    }
    return uri;
  }

  private InetAddress[] resolve(String host, String url) {
    InetAddress[] addresses;
    try {
      addresses = resolver.resolve(host);
    } catch (Exception ex) {
      throw forbidden(url);
    }
    if (addresses == null || addresses.length == 0) {
      throw forbidden(url);
    }
    return addresses;
  }

  /**
   * Lower-cases, strips IPv6 brackets and trailing dots so configuration and URLs compare equal.
   */
  static String normaliseHost(String host) {
    String normalised = host.trim().toLowerCase(Locale.ROOT);
    if (normalised.startsWith("[") && normalised.endsWith("]")) {
      normalised = normalised.substring(1, normalised.length() - 1);
    }
    while (normalised.endsWith(".")) {
      normalised = normalised.substring(0, normalised.length() - 1);
    }
    return normalised;
  }

  /**
   * Rejects non-canonical numeric hosts such as {@code 2130706433}, {@code 0x7f000001} and octal
   * forms. Dotted-quad hosts are accepted only when every octet is a canonical decimal 0-255.
   *
   * <p>The argument is already normalised (lower-case, IPv6 brackets stripped), so an IPv6 literal
   * is recognised by its colon and validated by the resolver.
   */
  private static boolean isCanonicalHost(String host) {
    if (host.contains(":")) {
      return true;
    }
    if (host.contains("0x")) {
      return false; // hexadecimal form of an IPv4 address
    }
    if (host.matches("\\d+")) {
      return false; // decimal integer form of an IPv4 address
    }
    if (host.matches("0[0-7]+")) {
      return false; // octal form of a single number
    }
    String[] parts = host.split("\\.");
    boolean numeric = true;
    for (String part : parts) {
      if (!part.matches("\\d+")) {
        numeric = false;
        break;
      }
    }
    if (!numeric) {
      return true; // ordinary DNS name
    }
    for (String part : parts) {
      if (part.length() > 3 || (part.length() > 1 && part.startsWith("0"))) {
        return false; // leading zero / octal-looking component
      }
      if (Integer.parseInt(part) > 255) {
        return false;
      }
    }
    return true;
  }

  private boolean isBlocked(InetAddress address) {
    if (address.isLoopbackAddress()
        || address.isLinkLocalAddress()
        || address.isSiteLocalAddress()
        || address.isAnyLocalAddress()
        || address.isMulticastAddress()) {
      return true;
    }
    if (address instanceof Inet6Address) {
      return isBlockedIpv6(address.getAddress());
    }
    return isBlockedIpv4(address.getAddress());
  }

  private boolean isBlockedIpv6(byte[] bytes) {
    if (isBlockedIpv4Mapped(bytes)) {
      return true;
    }
    if (isBlockedIpv4Compatible(bytes)) {
      return true;
    }
    if (isUniqueLocal(bytes)
        || isLinkLocalV6(bytes)
        || isMulticastV6(bytes)
        || isNapt64(bytes)
        || isSixToFour(bytes)
        || isAwsMetadataV6(bytes)) {
      return true;
    }
    return false;
  }

  private boolean isBlockedIpv4Mapped(byte[] bytes) {
    for (int index = 0; index < 10; index++) {
      if (bytes[index] != 0) {
        return false;
      }
    }
    if ((bytes[10] & 0xff) != 0xff || (bytes[11] & 0xff) != 0xff) {
      return false;
    }
    return isBlockedIpv4(Arrays.copyOfRange(bytes, 12, 16));
  }

  private boolean isBlockedIpv4Compatible(byte[] bytes) {
    for (int index = 0; index < 12; index++) {
      if (bytes[index] != 0) {
        return false;
      }
    }
    byte[] embedded = Arrays.copyOfRange(bytes, 12, 16);
    return !(embedded[0] == 0 && embedded[1] == 0 && embedded[2] == 0 && embedded[3] == 0)
        && isBlockedIpv4(embedded);
  }

  private boolean isUniqueLocal(byte[] bytes) {
    return (bytes[0] & 0xfe) == 0xfc; // fc00::/7
  }

  private boolean isLinkLocalV6(byte[] bytes) {
    return (bytes[0] & 0xff) == 0xfe && (bytes[1] & 0xc0) == 0x80; // fe80::/10
  }

  private boolean isMulticastV6(byte[] bytes) {
    return (bytes[0] & 0xff) == 0xff; // ff00::/8
  }

  private boolean isNapt64(byte[] bytes) {
    return bytes[0] == 0
        && bytes[1] == 0x64
        && (bytes[2] & 0xff) == 0xff
        && (bytes[3] & 0xff) == 0x9b
        && allZero(bytes, 4, 12)
        && isBlockedIpv4(Arrays.copyOfRange(bytes, 12, 16));
  }

  private boolean isSixToFour(byte[] bytes) {
    return (bytes[0] & 0xff) == 0x20
        && (bytes[1] & 0xff) == 0x02
        && isBlockedIpv4(Arrays.copyOfRange(bytes, 2, 6));
  }

  private boolean isAwsMetadataV6(byte[] bytes) {
    return (bytes[0] & 0xff) == 0xfd
        && bytes[1] == 0
        && (bytes[2] & 0xff) == 0x0e
        && (bytes[3] & 0xff) == 0xc2
        && allZero(bytes, 4, 14)
        && (bytes[14] & 0xff) == 0x02
        && (bytes[15] & 0xff) == 0x54;
  }

  private static boolean allZero(byte[] bytes, int from, int to) {
    for (int index = from; index < to; index++) {
      if (bytes[index] != 0) {
        return false;
      }
    }
    return true;
  }

  private boolean isBlockedIpv4(byte[] bytes) {
    int a = bytes[0] & 0xff;
    int b = bytes[1] & 0xff;
    int c = bytes[2] & 0xff;
    if (a == 0 || a == 10 || a == 127) {
      return true; // any-local, private 10/8, loopback
    }
    if (a == 169 && b == 254) {
      return true; // link-local, cloud metadata
    }
    if (a == 172 && b >= 16 && b <= 31) {
      return true; // private 172.16/12
    }
    if (a == 192 && b == 168) {
      return true; // private 192.168/16
    }
    if (a == 100 && b >= 64 && b <= 127) {
      return true; // CGNAT 100.64/10
    }
    if (a == 192 && b == 0 && (c == 0 || c == 2)) {
      return true; // 192.0.0.0/24, 192.0.2.0/24
    }
    if (a == 192 && b == 88 && c == 99) {
      return true; // 192.88.99.0/24 (6to4 relay anycast)
    }
    if (a == 198 && (b == 18 || b == 19)) {
      return true; // benchmark 198.18/15
    }
    if (a == 198 && b == 51 && c == 100) {
      return true; // documentation 198.51.100/24
    }
    if (a == 203 && b == 0 && c == 113) {
      return true; // documentation 203.0.113/24
    }
    return a >= 224; // multicast, reserved and broadcast
  }

  private static AwapException forbidden(String url) {
    return new AwapException(
        ErrorCode.FORBIDDEN,
        HttpStatus.FORBIDDEN,
        "Webhook target is not allowed (SSRF protection): " + url);
  }
}
