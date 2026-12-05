package com.awap.identity.domain;

import java.util.List;
import java.util.Objects;

/**
 * Everything the password policy needs to judge one candidate (issue #422).
 *
 * @param password the candidate in clear text; never logged or persisted by the policy
 * @param tenantSlug slug of the tenant the account belongs to, may be null
 * @param email account e-mail address, may be null
 * @param fullName account display name, may be null
 * @param previousHashes hashes of the account's recently used passwords, may be empty
 * @param matcher constant-time comparison used for the history check, may be null when there is no
 *     history to compare against
 */
public record PasswordCandidate(
    String password,
    String tenantSlug,
    String email,
    String fullName,
    List<String> previousHashes,
    PasswordMatcher matcher) {

  public PasswordCandidate {
    previousHashes = previousHashes == null ? List.of() : List.copyOf(previousHashes);
  }

  /** Candidate without any contextual identifiers or history. */
  public static PasswordCandidate of(String password) {
    return new PasswordCandidate(password, null, null, null, List.of(), null);
  }

  /**
   * Same candidate with the account context attached.
   *
   * <p>Kept as a method rather than a builder so call sites stay explicit about which identifiers
   * they enforce.
   */
  public PasswordCandidate withContext(String slug, String mail, String name) {
    return new PasswordCandidate(password, slug, mail, name, previousHashes, matcher);
  }

  /** Same candidate with the history to compare against. */
  public PasswordCandidate withHistory(List<String> hashes, PasswordMatcher passwordMatcher) {
    return new PasswordCandidate(
        password,
        tenantSlug,
        email,
        fullName,
        hashes,
        Objects.requireNonNull(passwordMatcher, "matcher"));
  }
}
