package com.awap.identity.domain;

/**
 * One rejected password rule (issue #422).
 *
 * <p>The code is the stable identifier used in {@code ProblemDetails.errors[].code}, audit log
 * fields and the {@code GET /api/v1/auth/password-policy} document, so the UI and the API describe
 * a rejection the same way. Messages never echo the rejected password.
 */
public enum PasswordRule {

  /** Empty, blank or missing password. */
  BLANK("password.blank", "A password is required."),
  /** Shorter than {@link PasswordPolicy#MIN_LENGTH}. */
  TOO_SHORT("password.too_short", "The password must be at least 12 characters long."),
  /** Longer than {@link PasswordPolicy#MAX_LENGTH}, which would make hashing needlessly costly. */
  TOO_LONG("password.too_long", "The password must be at most 128 characters long."),
  /** Fewer than {@link PasswordPolicy#MIN_CLASSES} character classes and not a long passphrase. */
  TOO_FEW_CLASSES(
      "password.too_few_classes",
      "The password must mix at least 3 of: lowercase, uppercase, digit, symbol."),
  /** Present in the bundled weak-password list. */
  COMMON_PASSWORD("password.common", "The password is one of the most commonly used passwords."),
  /** Contains the tenant slug, the e-mail local part or a name of the account holder. */
  CONTAINS_IDENTIFIER(
      "password.contains_identifier",
      "The password must not contain the tenant slug, e-mail address or name."),
  /** Matches one of the last {@link PasswordPolicy#HISTORY_DEPTH} passwords of the account. */
  REUSED_PASSWORD("password.reused", "The password was used recently and cannot be reused.");

  private final String code;
  private final String message;

  PasswordRule(String code, String message) {
    this.code = code;
    this.message = message;
  }

  /** Stable identifier, for example {@code password.too_short}. */
  public String code() {
    return code;
  }

  /** User-facing explanation; never contains password material. */
  public String message() {
    return message;
  }
}
