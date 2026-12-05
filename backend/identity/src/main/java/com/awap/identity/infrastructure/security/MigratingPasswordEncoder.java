package com.awap.identity.infrastructure.security;

import java.util.Map;
import org.springframework.security.crypto.argon2.Argon2PasswordEncoder;
import org.springframework.security.crypto.bcrypt.BCryptPasswordEncoder;
import org.springframework.security.crypto.password.DelegatingPasswordEncoder;
import org.springframework.security.crypto.password.PasswordEncoder;

/**
 * Password encoder that writes Argon2id and still reads the legacy BCrypt hashes (issue #422).
 *
 * <p>Existing rows store a bare BCrypt hash with no {@code {id}} prefix, which a plain {@link
 * DelegatingPasswordEncoder} refuses to read ("no PasswordEncoder mapped for id null"). This
 * encoder therefore falls back to BCrypt for unprefixed hashes and reports them as upgradable, so
 * the login path re-encodes them once and they become {@code {argon2}...} rows.
 *
 * <p>Parameters follow the current OWASP guidance and the issue's cost budget: 19 MiB of memory, 2
 * iterations, 1 lane, 16-byte salt, 32-byte hash. They are constants rather than properties so a
 * configuration change cannot silently weaken stored hashes; changing them later is a migration,
 * not a deployment toggle.
 */
public final class MigratingPasswordEncoder implements PasswordEncoder {

  /** Identifier written into encoded hashes and used by the delegate map. */
  public static final String ENCODING_ID = "argon2";

  /** Argon2id salt length in bytes. */
  public static final int SALT_LENGTH = 16;

  /** Argon2id output length in bytes. */
  public static final int HASH_LENGTH = 32;

  /** Argon2id parallelism (lanes). */
  public static final int PARALLELISM = 1;

  /** Argon2id memory cost in KiB (19 MiB). */
  public static final int MEMORY_KIB = 19_456;

  /** Argon2id iteration count. */
  public static final int ITERATIONS = 2;

  private static final String PREFIX = "{";

  private final DelegatingPasswordEncoder delegate;

  public MigratingPasswordEncoder() {
    this(argon2(), new BCryptPasswordEncoder());
  }

  MigratingPasswordEncoder(Argon2PasswordEncoder argon2, BCryptPasswordEncoder bcrypt) {
    Map<String, PasswordEncoder> encoders = Map.of(ENCODING_ID, argon2, "bcrypt", bcrypt);
    DelegatingPasswordEncoder delegating = new DelegatingPasswordEncoder(ENCODING_ID, encoders);
    // Hashes written before this issue have no prefix: read them with BCrypt instead of failing.
    delegating.setDefaultPasswordEncoderForMatches(bcrypt);
    this.delegate = delegating;
  }

  /** Argon2id encoder with the parameters documented on this class. */
  public static Argon2PasswordEncoder argon2() {
    return new Argon2PasswordEncoder(SALT_LENGTH, HASH_LENGTH, PARALLELISM, MEMORY_KIB, ITERATIONS);
  }

  @Override
  public String encode(CharSequence rawPassword) {
    return delegate.encode(rawPassword);
  }

  @Override
  public boolean matches(CharSequence rawPassword, String encodedPassword) {
    if (rawPassword == null || encodedPassword == null || encodedPassword.isBlank()) {
      return false;
    }
    return delegate.matches(rawPassword, encodedPassword);
  }

  /**
   * True when the stored hash is not an Argon2id hash written by this encoder: a bare legacy BCrypt
   * hash or an explicitly prefixed BCrypt hash. The login path re-encodes when this is true.
   */
  @Override
  public boolean upgradeEncoding(String encodedPassword) {
    if (encodedPassword == null || encodedPassword.isBlank()) {
      return true;
    }
    if (!encodedPassword.startsWith(PREFIX)) {
      // Legacy BCrypt-10 hash without an identifier.
      return true;
    }
    if (!encodedPassword.startsWith("{" + ENCODING_ID + "}")) {
      return true;
    }
    return delegate.upgradeEncoding(encodedPassword);
  }
}
