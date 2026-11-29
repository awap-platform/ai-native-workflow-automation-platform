package com.awap.identity.infrastructure.security;

import jakarta.servlet.http.HttpServletRequest;
import java.net.InetAddress;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.security.web.util.matcher.IpAddressMatcher;
import org.springframework.stereotype.Component;

/**
 * Resolves the client IP without trusting a user-supplied {@code X-Forwarded-For} (issue #404).
 *
 * <p>{@code awap.security.trusted-proxies} is a comma-separated CIDR list. When it is empty (the
 * safe default) XFF is ignored entirely and {@code remoteAddr} is used. When the immediate peer is
 * trusted, XFF is walked right-to-left and the first hop that is not a trusted proxy is returned.
 * Unparsable values are skipped so a malformed header cannot break authentication.
 */
@Component
public class ClientIpResolver {

  private final List<IpAddressMatcher> trustedProxies;

  @Autowired
  public ClientIpResolver(@Value("${awap.security.trusted-proxies:}") String trustedProxies) {
    this(parse(trustedProxies));
  }

  ClientIpResolver(List<IpAddressMatcher> trustedProxies) {
    this.trustedProxies = List.copyOf(trustedProxies);
  }

  /** A resolver that never trusts a forwarded header (tests and direct deployments). */
  public static ClientIpResolver none() {
    return new ClientIpResolver(List.of());
  }

  public String resolve(HttpServletRequest request) {
    String remote = request.getRemoteAddr();
    if (!isTrusted(remote)) {
      return remote;
    }
    String forwarded = request.getHeader("X-Forwarded-For");
    if (forwarded == null || forwarded.isBlank()) {
      return remote;
    }
    String[] hops = forwarded.split(",", -1);
    for (int index = hops.length - 1; index >= 0; index--) {
      String candidate = hops[index].trim();
      if (candidate.isEmpty() || !isAddress(candidate)) {
        continue;
      }
      if (!isTrusted(candidate)) {
        return candidate;
      }
    }
    return remote;
  }

  /** Normalises an IPv6 address to its /64 prefix before it becomes a rate-limit key. */
  public String rateLimitKey(HttpServletRequest request) {
    return normalize(resolve(request));
  }

  static String normalize(String ip) {
    try {
      byte[] address = InetAddress.getByName(ip).getAddress();
      if (address.length == 16) {
        byte[] prefix = Arrays.copyOf(address, 16);
        for (int index = 8; index < prefix.length; index++) {
          prefix[index] = 0;
        }
        return InetAddress.getByAddress(prefix).getHostAddress() + "/64";
      }
    } catch (Exception ex) {
      return ip;
    }
    return ip;
  }

  private boolean isTrusted(String ip) {
    if (trustedProxies.isEmpty() || ip == null || ip.isBlank()) {
      return false;
    }
    for (IpAddressMatcher matcher : trustedProxies) {
      try {
        if (matcher.matches(ip)) {
          return true;
        }
      } catch (IllegalArgumentException ignored) {
        // An unparsable candidate is not trusted.
      }
    }
    return false;
  }

  private static boolean isAddress(String value) {
    try {
      InetAddress.getByName(value);
      return true;
    } catch (Exception ex) {
      return false;
    }
  }

  private static List<IpAddressMatcher> parse(String configured) {
    if (configured == null || configured.isBlank()) {
      return List.of();
    }
    List<IpAddressMatcher> matchers = new ArrayList<>();
    for (String cidr : configured.split(",")) {
      String trimmed = cidr.trim();
      if (!trimmed.isEmpty()) {
        matchers.add(new IpAddressMatcher(trimmed));
      }
    }
    return matchers;
  }
}
