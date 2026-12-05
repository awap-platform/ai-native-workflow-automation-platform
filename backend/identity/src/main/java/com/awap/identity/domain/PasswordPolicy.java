package com.awap.identity.domain;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

/**
 * Server-side password policy (issue #422).
 *
 * <p>Before this class the only policy lived in the browser ({@code
 * frontend/lib/passwordPolicy.ts}), so any direct API caller — a script, an integration, the
 * Copilot tool path — could create an account with {@code password=123456}. The rules are now
 * enforced in the domain, framework-free and deterministic:
 *
 * <ul>
 *   <li>length between {@value #MIN_LENGTH} and {@value #MAX_LENGTH} characters (the upper bound
 *       keeps hashing cost bounded);
 *   <li>at least {@value #MIN_CLASSES} of the four character classes, or a passphrase of at least
 *       {@value #PASSPHRASE_MIN_LENGTH} characters;
 *   <li>not in the bundled weak-password list ({@link WeakPasswordList});
 *   <li>does not contain the tenant slug, the e-mail address/local part or a name token;
 *   <li>not one of the last {@value #HISTORY_DEPTH} passwords of the account.
 * </ul>
 *
 * <p>The policy judges a candidate; it never hashes, stores or logs the clear-text value.
 */
public final class PasswordPolicy {

  public static final int MIN_LENGTH = 12;
  public static final int MAX_LENGTH = 128;
  public static final int MIN_CLASSES = 3;
  public static final int PASSPHRASE_MIN_LENGTH = 20;
  public static final int HISTORY_DEPTH = 5;

  /** Shorter identifiers are ignored: rejecting every password containing "a" helps nobody. */
  public static final int MIN_IDENTIFIER_LENGTH = 3;

  private static final String SYMBOL_PATTERN = "[^A-Za-z0-9]";

  private final WeakPasswordList weakPasswords;

  public PasswordPolicy(WeakPasswordList weakPasswords) {
    this.weakPasswords = weakPasswords;
  }

  /** Policy backed by a freshly loaded bundled weak-password list. */
  public static PasswordPolicy withBundledWeakPasswordList() {
    return new PasswordPolicy(WeakPasswordList.loadDefault());
  }

  /**
   * The policy shared by the constraint validator, the use cases and the policy endpoint.
   *
   * <p>The weak list is immutable and costs about ten thousand hash-set insertions to read, so it
   * is loaded once per JVM. A single instance is also what keeps the published rules and the
   * enforced rules identical.
   */
  public static PasswordPolicy defaultPolicy() {
    return Holder.INSTANCE;
  }

  private static final class Holder {
    private static final PasswordPolicy INSTANCE = PasswordPolicy.withBundledWeakPasswordList();
  }

  /**
   * Every rule the candidate violates, in a stable order; empty when the password is acceptable.
   */
  public List<PasswordRule> evaluate(PasswordCandidate candidate) {
    if (candidate == null || candidate.password() == null || candidate.password().isBlank()) {
      return List.of(PasswordRule.BLANK);
    }
    String password = candidate.password();
    List<PasswordRule> violations = new ArrayList<>(4);
    if (password.length() < MIN_LENGTH) {
      violations.add(PasswordRule.TOO_SHORT);
    }
    if (password.length() > MAX_LENGTH) {
      violations.add(PasswordRule.TOO_LONG);
    }
    if (characterClasses(password) < MIN_CLASSES && password.length() < PASSPHRASE_MIN_LENGTH) {
      violations.add(PasswordRule.TOO_FEW_CLASSES);
    }
    if (weakPasswords.contains(password)) {
      violations.add(PasswordRule.COMMON_PASSWORD);
    }
    if (containsIdentifier(password, candidate)) {
      violations.add(PasswordRule.CONTAINS_IDENTIFIER);
    }
    if (reusesHistory(password, candidate)) {
      violations.add(PasswordRule.REUSED_PASSWORD);
    }
    return List.copyOf(violations);
  }

  /** True when the candidate satisfies every rule. */
  public boolean isAcceptable(PasswordCandidate candidate) {
    return evaluate(candidate).isEmpty();
  }

  /** Number of distinct character classes present: lowercase, uppercase, digit, symbol. */
  public static int characterClasses(String password) {
    if (password == null || password.isEmpty()) {
      return 0;
    }
    int classes = 0;
    if (password.chars().anyMatch(Character::isLowerCase)) {
      classes++;
    }
    if (password.chars().anyMatch(Character::isUpperCase)) {
      classes++;
    }
    if (password.chars().anyMatch(Character::isDigit)) {
      classes++;
    }
    if (password.matches(".*" + SYMBOL_PATTERN + ".*")) {
      classes++;
    }
    return classes;
  }

  /** The published rule set; the UI renders this instead of hard-coding a second copy. */
  public Rules rules() {
    return new Rules(
        MIN_LENGTH,
        MAX_LENGTH,
        MIN_CLASSES,
        PASSPHRASE_MIN_LENGTH,
        HISTORY_DEPTH,
        weakPasswords.size(),
        List.of(PasswordRule.values()));
  }

  private boolean containsIdentifier(String password, PasswordCandidate candidate) {
    String normalized = password.toLowerCase(Locale.ROOT);
    return contains(normalized, candidate.tenantSlug())
        || contains(normalized, candidate.email())
        || contains(normalized, localPart(candidate.email()))
        || containsAnyNameToken(normalized, candidate.fullName());
  }

  private static boolean containsAnyNameToken(String normalizedPassword, String fullName) {
    if (fullName == null || fullName.isBlank()) {
      return false;
    }
    for (String token : fullName.trim().split("\\s+")) {
      if (contains(normalizedPassword, token)) {
        return true;
      }
    }
    return false;
  }

  private static boolean contains(String normalizedPassword, String value) {
    if (value == null) {
      return false;
    }
    String normalizedValue = value.trim().toLowerCase(Locale.ROOT);
    return normalizedValue.length() >= MIN_IDENTIFIER_LENGTH
        && normalizedPassword.contains(normalizedValue);
  }

  private static String localPart(String email) {
    if (email == null) {
      return null;
    }
    int at = email.indexOf('@');
    return at > 0 ? email.substring(0, at) : email;
  }

  private boolean reusesHistory(String password, PasswordCandidate candidate) {
    if (candidate.previousHashes().isEmpty() || candidate.matcher() == null) {
      return false;
    }
    for (String previous : candidate.previousHashes()) {
      if (previous != null && candidate.matcher().matches(password, previous)) {
        return true;
      }
    }
    return false;
  }

  /**
   * Published rule set of the policy.
   *
   * @param weakPasswordCount size of the bundled weak list, so the UI can show what is checked
   * @param rules every rule with its stable code and message
   */
  public record Rules(
      int minLength,
      int maxLength,
      int minClasses,
      int passphraseMinLength,
      int historyDepth,
      int weakPasswordCount,
      List<PasswordRule> rules) {}
}
