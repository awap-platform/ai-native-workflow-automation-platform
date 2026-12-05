package com.awap.identity.interfaces.validation;

import static org.assertj.core.api.Assertions.assertThat;

import jakarta.validation.ConstraintViolation;
import jakarta.validation.Validation;
import jakarta.validation.Validator;
import java.util.Set;
import org.junit.jupiter.api.Test;

/** The {@code @ValidPassword} constraint (issue #422). */
class ValidPasswordTest {

  private static final Validator VALIDATOR =
      Validation.buildDefaultValidatorFactory().getValidator();

  /** Minimal bean so the annotation is exercised the way a request DTO uses it. */
  private static final class Holder {
    @ValidPassword private String password;

    Holder(String password) {
      this.password = password;
    }
  }

  private static Set<ConstraintViolation<Holder>> validate(String password) {
    return VALIDATOR.validate(new Holder(password));
  }

  @Test
  void acceptsAStrongPassword() {
    assertThat(validate("Str0ng-Passw0rd!")).isEmpty();
  }

  @Test
  void acceptsAPassphrase() {
    assertThat(validate("correct horse battery staple")).isEmpty();
  }

  @Test
  void letsNullAndBlankThroughForOptionalFields() {
    assertThat(validate(null)).isEmpty();
    assertThat(validate("   ")).isEmpty();
  }

  @Test
  void rejectsAWeakPasswordWithTheRuleMessage() {
    Set<ConstraintViolation<Holder>> violations = validate("123456");

    assertThat(violations).hasSize(1);
    assertThat(violations.iterator().next().getMessage()).contains("at least 12 characters");
  }

  @Test
  void rejectsATooLongPassword() {
    Set<ConstraintViolation<Holder>> violations = validate("A1!" + "a".repeat(130));

    assertThat(violations).hasSize(1);
    assertThat(violations.iterator().next().getMessage()).contains("at most 128");
  }

  @Test
  void rejectsTooFewCharacterClasses() {
    Set<ConstraintViolation<Holder>> violations = validate("alllowercaseonly1");

    assertThat(violations).hasSize(1);
    assertThat(violations.iterator().next().getMessage()).contains("3 of");
  }

  @Test
  void reportsASingleViolationWhenSeveralRulesBreak() {
    // "password123" is too short, too simple and in the bundled list; the constraint reports one
    // message so a request does not repeat itself for the same field.
    Set<ConstraintViolation<Holder>> violations = validate("password123");

    assertThat(violations).hasSize(1);
    assertThat(violations.iterator().next().getMessage()).isNotBlank();
  }

  @Test
  void theConstraintIsAvailableOnRequests() {
    assertThat(ValidPassword.class.isAnnotation()).isTrue();
  }
}
