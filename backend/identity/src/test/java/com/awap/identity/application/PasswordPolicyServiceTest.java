package com.awap.identity.application;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.awap.common.api.AwapValidationException;
import com.awap.common.api.ProblemDetails;
import com.awap.identity.domain.PasswordPolicy;
import com.awap.identity.domain.WeakPasswordList;
import java.util.List;
import java.util.UUID;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.security.crypto.password.PasswordEncoder;

/** Use-case level enforcement of the password policy (issue #422). */
@ExtendWith(MockitoExtension.class)
class PasswordPolicyServiceTest {

  private static final PasswordPolicy POLICY =
      new PasswordPolicy(WeakPasswordList.of(List.of("password", "123456")));
  private static final UUID TENANT = UUID.randomUUID();
  private static final UUID USER = UUID.randomUUID();

  @Mock private PasswordHistoryService history;
  @Mock private PasswordEncoder passwordEncoder;

  private PasswordPolicyService service;

  @BeforeEach
  void setUp() {
    service = new PasswordPolicyService(POLICY, history, passwordEncoder);
  }

  @Test
  void acceptsAStrongPasswordWithoutTouchingTheHistory() {
    when(history.recentHashes(TENANT, USER)).thenReturn(List.of());

    service.enforce(
        "password", "Str0ng-Passw0rd!", TENANT, USER, "acme", "admin@acme.com", "Admin User");

    verify(passwordEncoder, never()).encode(anyString());
  }

  @Test
  void rejectsAWeakPasswordBeforeHashingWithOneViolationPerRule() {
    assertThatThrownBy(
            () ->
                service.enforce(
                    "adminPassword", "123456", null, null, "acme", "admin@acme.com", "Admin"))
        .isInstanceOf(AwapValidationException.class)
        .satisfies(
            thrown -> {
              List<ProblemDetails.FieldViolation> errors =
                  ((AwapValidationException) thrown).errors();
              assertThat(errors).isNotEmpty();
              assertThat(errors)
                  .allSatisfy(error -> assertThat(error.field()).isEqualTo("adminPassword"));
              assertThat(errors)
                  .extracting(ProblemDetails.FieldViolation::code)
                  .contains(PasswordRuleCode.COMMON, PasswordRuleCode.TOO_SHORT);
            });
    verify(passwordEncoder, never()).encode(anyString());
  }

  @Test
  void rejectsAReusedPasswordUsingTheStoredHistory() {
    when(history.recentHashes(TENANT, USER)).thenReturn(List.of("{argon2}previous"));
    when(passwordEncoder.matches("Str0ng-Passw0rd!", "{argon2}previous")).thenReturn(true);

    assertThatThrownBy(
            () ->
                service.enforce(
                    "password", "Str0ng-Passw0rd!", TENANT, USER, "acme", "a@b.co", "A B"))
        .isInstanceOf(AwapValidationException.class)
        .satisfies(
            thrown ->
                assertThat(((AwapValidationException) thrown).errors())
                    .extracting(ProblemDetails.FieldViolation::code)
                    .containsExactly(PasswordRuleCode.REUSED));
  }

  @Test
  void remembersAnAcceptedHashAndPublishesTheRules() {
    service.remember(TENANT, USER, "{argon2}hash");

    verify(history).record(TENANT, USER, "{argon2}hash");
    assertThat(service.rules().minLength()).isEqualTo(PasswordPolicy.MIN_LENGTH);
  }

  /** Codes used by the assertions; kept local so a rule rename breaks one place. */
  private static final class PasswordRuleCode {
    static final String COMMON = "password.common";
    static final String TOO_SHORT = "password.too_short";
    static final String REUSED = "password.reused";
  }
}
