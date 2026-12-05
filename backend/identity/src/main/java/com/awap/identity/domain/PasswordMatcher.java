package com.awap.identity.domain;

/**
 * Port that lets the password policy check password history without depending on Spring Security
 * (issue #422).
 *
 * <p>The domain decides whether a password was used before; the infrastructure supplies the
 * constant-time hash comparison. Tests use a fake matcher, production binds the encoder.
 */
@FunctionalInterface
public interface PasswordMatcher {

  /**
   * @param rawPassword the candidate password in clear text
   * @param encodedPassword a stored hash of a previously used password
   */
  boolean matches(String rawPassword, String encodedPassword);
}
