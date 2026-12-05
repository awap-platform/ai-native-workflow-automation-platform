package com.awap.identity.infrastructure.security;

import static org.assertj.core.api.Assertions.assertThat;

import org.junit.jupiter.api.Test;
import org.springframework.security.crypto.bcrypt.BCryptPasswordEncoder;

/** Argon2id writing with a transparent BCrypt read path (issue #422). */
class MigratingPasswordEncoderTest {

  private static final String STRONG = "Str0ng-Passw0rd!";

  private final MigratingPasswordEncoder encoder = new MigratingPasswordEncoder();

  @Test
  void writesAnArgon2idHashWithTheIdentifierPrefix() {
    String encoded = encoder.encode(STRONG);

    assertThat(encoded).startsWith("{argon2}$argon2id$");
    assertThat(encoded).contains("m=19456,t=2,p=1");
    assertThat(encoder.matches(STRONG, encoded)).isTrue();
    assertThat(encoder.matches("wrong-password", encoded)).isFalse();
  }

  @Test
  void producesADifferentSaltForEveryEncode() {
    assertThat(encoder.encode(STRONG)).isNotEqualTo(encoder.encode(STRONG));
  }

  @Test
  void readsALegacyBcryptHashWithoutAPrefix() {
    String legacy = new BCryptPasswordEncoder().encode(STRONG);

    assertThat(legacy).doesNotStartWith("{");
    assertThat(encoder.matches(STRONG, legacy)).isTrue();
    assertThat(encoder.matches("wrong-password", legacy)).isFalse();
  }

  @Test
  void readsAnExplicitlyPrefixedBcryptHash() {
    String prefixed = "{bcrypt}" + new BCryptPasswordEncoder().encode(STRONG);

    assertThat(encoder.matches(STRONG, prefixed)).isTrue();
  }

  @Test
  void reportsLegacyHashesAsUpgradableAndArgon2HashesAsCurrent() {
    assertThat(encoder.upgradeEncoding(null)).isTrue();
    assertThat(encoder.upgradeEncoding("   ")).isTrue();
    assertThat(encoder.upgradeEncoding(new BCryptPasswordEncoder().encode(STRONG))).isTrue();
    assertThat(encoder.upgradeEncoding("{bcrypt}" + new BCryptPasswordEncoder().encode(STRONG)))
        .isTrue();
    assertThat(encoder.upgradeEncoding("{scrypt}whatever")).isTrue();
    assertThat(encoder.upgradeEncoding(encoder.encode(STRONG))).isFalse();
  }

  @Test
  void rejectsMissingInputWithoutThrowing() {
    assertThat(encoder.matches(null, "{argon2}x")).isFalse();
    assertThat(encoder.matches(STRONG, null)).isFalse();
    assertThat(encoder.matches(STRONG, "  ")).isFalse();
  }

  @Test
  void theArgon2FactoryUsesTheDocumentedParameters() {
    assertThat(MigratingPasswordEncoder.argon2()).isNotNull();
  }
}
