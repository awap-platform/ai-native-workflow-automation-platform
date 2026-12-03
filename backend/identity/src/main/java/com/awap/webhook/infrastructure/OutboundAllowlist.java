package com.awap.webhook.infrastructure;

import com.awap.common.api.AwapException;
import com.awap.common.api.ErrorCode;
import java.net.IDN;
import java.net.URI;
import java.util.Arrays;
import java.util.Locale;
import java.util.Set;
import java.util.stream.Collectors;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Component;

/**
 * Restricts outbound webhook targets to an explicit host allowlist (fail-closed).
 *
 * <p>Configured entries and request hosts are normalised before comparison (lower-case, IDN to
 * ASCII, IPv6 brackets and trailing dots removed), so {@code Example.COM.} matches {@code
 * example.com}. An entry of the form {@code *.example.com} matches any non-empty subdomain of
 * {@code example.com} but not the apex domain itself.
 */
@Component
public class OutboundAllowlist {

  private final Set<String> allowedHosts;

  public OutboundAllowlist(@Value("${awap.webhook.allowed-hosts:}") String allowedHosts) {
    this.allowedHosts =
        Arrays.stream(allowedHosts.split(","))
            .map(OutboundAllowlist::normaliseEntry)
            .filter(host -> !host.isEmpty())
            .collect(Collectors.toUnmodifiableSet());
  }

  public void assertAllowed(String url) {
    URI uri;
    try {
      uri = URI.create(url);
    } catch (IllegalArgumentException ex) {
      throw forbidden(url);
    }
    String host = normalise(uri.getHost());
    if (host.isEmpty() || !isAllowed(host)) {
      throw forbidden(url);
    }
  }

  private boolean isAllowed(String host) {
    if (allowedHosts.contains(host)) {
      return true;
    }
    for (String entry : allowedHosts) {
      if (entry.startsWith("*.") && host.endsWith(entry.substring(1))) {
        return true;
      }
    }
    return false;
  }

  private static String normaliseEntry(String entry) {
    String candidate = entry.trim();
    if (candidate.startsWith("*.")) {
      return "*." + normalise(candidate.substring(2));
    }
    return normalise(candidate);
  }

  static String normalise(String host) {
    if (host == null) {
      return "";
    }
    String candidate = host.trim().toLowerCase(Locale.ROOT);
    if (candidate.startsWith("[") && candidate.endsWith("]")) {
      candidate = candidate.substring(1, candidate.length() - 1);
    }
    while (candidate.endsWith(".")) {
      candidate = candidate.substring(0, candidate.length() - 1);
    }
    if (candidate.isEmpty()) {
      return "";
    }
    try {
      return IDN.toASCII(candidate);
    } catch (IllegalArgumentException ex) {
      return candidate;
    }
  }

  private static AwapException forbidden(String url) {
    return new AwapException(
        ErrorCode.FORBIDDEN, HttpStatus.FORBIDDEN, "Webhook target is not allowlisted: " + url);
  }
}
