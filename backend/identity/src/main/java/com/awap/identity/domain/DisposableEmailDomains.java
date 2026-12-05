package com.awap.identity.domain;

import java.util.Locale;
import java.util.Set;

/**
 * Disposable-mailbox blocklist for public signup (issue #424).
 *
 * <p>A throwaway address lets one person create unlimited tenants, so the domains are rejected
 * before the tenant row is written. The list holds the providers seen in abuse reports; it is
 * deliberately short and cheap to extend.
 */
public final class DisposableEmailDomains {

  private static final Set<String> DOMAINS =
      Set.of(
          "mailinator.com",
          "guerrillamail.com",
          "guerrillamail.net",
          "10minutemail.com",
          "temp-mail.org",
          "tempmail.com",
          "throwawaymail.com",
          "yopmail.com",
          "sharklasers.com",
          "getnada.com",
          "dispostable.com",
          "trashmail.com",
          "maildrop.cc",
          "spam4.me",
          "fakeinbox.com",
          "mytemp.email",
          "mohmal.com",
          "emailondeck.com",
          "moakt.com");

  private DisposableEmailDomains() {}

  /** The domain part of {@code email}, lower-cased, or an empty string when malformed. */
  public static String domainOf(String email) {
    if (email == null) {
      return "";
    }
    int at = email.lastIndexOf('@');
    if (at < 0 || at == email.length() - 1) {
      return "";
    }
    return email.substring(at + 1).trim().toLowerCase(Locale.ROOT);
  }

  public static boolean isDisposable(String email) {
    String domain = domainOf(email);
    return !domain.isEmpty()
        && (DOMAINS.contains(domain)
            || DOMAINS.stream().anyMatch(known -> domain.endsWith("." + known)));
  }

  public static Set<String> blockedDomains() {
    return DOMAINS;
  }
}
