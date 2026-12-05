package com.awap.identity.interfaces.dto;

import com.awap.identity.domain.PasswordPolicy;
import com.awap.identity.domain.PasswordRule;
import java.util.List;

/**
 * The password policy served to the UI (issue #422).
 *
 * <p>The frontend renders its hints and its client-side check from this document instead of
 * duplicating the numbers, which is what let the browser (12 characters) and the backend (8) drift
 * apart before.
 */
public record PasswordPolicyResponse(
    int minLength,
    int maxLength,
    int minClasses,
    int passphraseMinLength,
    int historyDepth,
    int weakPasswordCount,
    List<RuleDefinition> rules) {

  /** One rule with the stable code the API reports in {@code errors[].code}. */
  public record RuleDefinition(String code, String message) {

    public static RuleDefinition from(PasswordRule rule) {
      return new RuleDefinition(rule.code(), rule.message());
    }
  }

  public static PasswordPolicyResponse from(PasswordPolicy.Rules rules) {
    return new PasswordPolicyResponse(
        rules.minLength(),
        rules.maxLength(),
        rules.minClasses(),
        rules.passphraseMinLength(),
        rules.historyDepth(),
        rules.weakPasswordCount(),
        rules.rules().stream().map(RuleDefinition::from).toList());
  }
}
