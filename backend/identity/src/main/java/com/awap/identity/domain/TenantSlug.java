package com.awap.identity.domain;

import java.util.Locale;
import java.util.Set;
import java.util.regex.Pattern;

/**
 * Naming rules for a public tenant slug (issue #424).
 *
 * <p>The slug becomes a hostname label and a URL segment, so it is restricted to lower-case ASCII
 * letters, digits and inner hyphens, and a fixed list of infrastructure names is reserved to stop
 * brand and DNS squatting ({@code admin}, {@code api}, {@code www}, …).
 */
public final class TenantSlug {

  /** 3–40 characters, must start and end with an alphanumeric, hyphens only inside. */
  public static final Pattern PATTERN = Pattern.compile("^[a-z0-9](?:[a-z0-9-]{1,38})[a-z0-9]$");

  public static final int MIN_LENGTH = 3;
  public static final int MAX_LENGTH = 40;

  /** Infrastructure and brand names a public signup may never take. */
  public static final Set<String> RESERVED =
      Set.of(
          "admin",
          "api",
          "app",
          "www",
          "internal",
          "static",
          "assets",
          "support",
          "billing",
          "awap",
          "status",
          "docs",
          "login",
          "signup",
          "mail",
          "smtp",
          "ftp",
          "ns1",
          "ns2",
          "localhost",
          "test",
          "staging",
          "prod",
          "production");

  /** Why a slug was rejected; the service maps it onto an API error code. */
  public enum Violation {
    EMPTY,
    TOO_SHORT,
    TOO_LONG,
    INVALID_FORMAT,
    RESERVED
  }

  /** Thrown with the concrete violation so the API can answer with a stable code. */
  public static final class Invalid extends RuntimeException {
    private final Violation violation;

    Invalid(Violation violation, String message) {
      super(message);
      this.violation = violation;
    }

    public Violation violation() {
      return violation;
    }
  }

  private TenantSlug() {}

  /**
   * Normalises and validates a requested slug.
   *
   * @return the canonical slug (trimmed, lower-cased)
   * @throws Invalid when the slug breaks a rule
   */
  public static String normalise(String raw) {
    if (raw == null || raw.isBlank()) {
      throw new Invalid(Violation.EMPTY, "The tenant slug is required.");
    }
    String slug = raw.trim().toLowerCase(Locale.ROOT);
    if (slug.length() < MIN_LENGTH) {
      throw new Invalid(Violation.TOO_SHORT, "The tenant slug must have at least 3 characters.");
    }
    if (slug.length() > MAX_LENGTH) {
      throw new Invalid(Violation.TOO_LONG, "The tenant slug must have at most 40 characters.");
    }
    if (!PATTERN.matcher(slug).matches()) {
      throw new Invalid(
          Violation.INVALID_FORMAT,
          "The tenant slug may only contain lower-case letters, digits and inner hyphens.");
    }
    if (RESERVED.contains(slug)) {
      throw new Invalid(Violation.RESERVED, "This tenant slug is reserved.");
    }
    return slug;
  }

  /** True when the slug is syntactically valid and not reserved; for tests and tooling. */
  public static boolean isValid(String raw) {
    try {
      normalise(raw);
      return true;
    } catch (Invalid rejected) {
      return false;
    }
  }
}
