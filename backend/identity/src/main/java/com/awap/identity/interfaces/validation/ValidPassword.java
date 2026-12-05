package com.awap.identity.interfaces.validation;

import jakarta.validation.Constraint;
import jakarta.validation.Payload;
import java.lang.annotation.Documented;
import java.lang.annotation.ElementType;
import java.lang.annotation.Retention;
import java.lang.annotation.RetentionPolicy;
import java.lang.annotation.Target;

/**
 * Enforces the server-side password policy on a request field (issue #422).
 *
 * <p>The constraint covers the rules that need no account context: length, character classes and
 * the weak-password list. Rules that depend on the account (tenant slug, e-mail, name, password
 * history) are evaluated by {@link com.awap.identity.domain.PasswordPolicy} in the use case and
 * reported through the same {@code ProblemDetails.errors[]} shape.
 *
 * <p>{@code null} and blank values pass the constraint so an optional field (accept invitation for
 * an existing user) is not rejected here; the use case still requires a password where one is
 * needed.
 */
@Documented
@Constraint(validatedBy = PasswordConstraintValidator.class)
@Target({ElementType.FIELD, ElementType.PARAMETER, ElementType.RECORD_COMPONENT})
@Retention(RetentionPolicy.RUNTIME)
public @interface ValidPassword {

  String message() default "The password does not meet the password policy.";

  Class<?>[] groups() default {};

  Class<? extends Payload>[] payload() default {};
}
