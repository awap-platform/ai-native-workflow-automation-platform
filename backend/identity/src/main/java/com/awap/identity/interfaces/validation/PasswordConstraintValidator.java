package com.awap.identity.interfaces.validation;

import com.awap.identity.domain.PasswordCandidate;
import com.awap.identity.domain.PasswordPolicy;
import com.awap.identity.domain.PasswordRule;
import jakarta.validation.ConstraintValidator;
import jakarta.validation.ConstraintValidatorContext;
import java.util.List;

/**
 * Validator behind {@link ValidPassword} (issue #422).
 *
 * <p>Only context-free rules are evaluated here. The single {@link PasswordPolicy} instance is the
 * same one the use cases and the policy endpoint use, so the annotation, the API document and the
 * service cannot drift; the weak list is loaded once.
 */
public class PasswordConstraintValidator implements ConstraintValidator<ValidPassword, String> {

  private static final List<PasswordRule> CONTEXT_FREE_RULES =
      List.of(
          PasswordRule.TOO_SHORT,
          PasswordRule.TOO_LONG,
          PasswordRule.TOO_FEW_CLASSES,
          PasswordRule.COMMON_PASSWORD);

  @Override
  public boolean isValid(String value, ConstraintValidatorContext context) {
    if (value == null || value.isBlank()) {
      // Optional field: the use case decides whether a password is required at all.
      return true;
    }
    List<PasswordRule> violations =
        PasswordPolicy.defaultPolicy()
            .evaluate(new PasswordCandidate(value, null, null, null, List.of(), null));
    List<PasswordRule> contextFree =
        violations.stream().filter(CONTEXT_FREE_RULES::contains).toList();
    if (contextFree.isEmpty()) {
      return true;
    }
    // Report the most specific violation as the field message; the code stays stable for clients.
    PasswordRule first = contextFree.getFirst();
    context.disableDefaultConstraintViolation();
    context.buildConstraintViolationWithTemplate(first.message()).addConstraintViolation();
    return false;
  }
}
