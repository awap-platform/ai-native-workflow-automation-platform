package com.awap.identity.application;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import org.junit.jupiter.api.Test;

/** Optional proof-of-work challenge for signup (issue #424). */
class SignupProofOfWorkTest {

  private static final String EMAIL = "admin@acme.com";

  @Test
  void disabledAlwaysAcceptsEvenWithoutAProof() {
    SignupProofOfWork disabled = new SignupProofOfWork(false, 20);

    assertThat(disabled.isEnabled()).isFalse();
    assertThat(disabled.verify(EMAIL, null)).isTrue();
    assertThat(disabled.verify(null, "anything")).isTrue();
  }

  @Test
  void enabledAcceptsAMinedNonceAndRejectsEverythingElse() {
    SignupProofOfWork pow = new SignupProofOfWork(true, 8);
    String nonce = mine(EMAIL, 8);

    assertThat(pow.verify(EMAIL, nonce)).isTrue();
    assertThat(pow.verify(EMAIL, "definitely-not-mined")).isFalse();
    assertThat(pow.verify("other@acme.com", nonce)).isFalse();
  }

  @Test
  void enabledRejectsMissingOrBlankProofs() {
    SignupProofOfWork pow = new SignupProofOfWork(true, 8);

    assertThat(pow.verify(EMAIL, null)).isFalse();
    assertThat(pow.verify(EMAIL, "  ")).isFalse();
    assertThat(pow.verify(null, "nonce")).isFalse();
  }

  @Test
  void difficultyIsClampedToASaneRange() {
    assertThat(new SignupProofOfWork(true, -5).difficultyBits()).isZero();
    assertThat(new SignupProofOfWork(true, 99).difficultyBits()).isEqualTo(30);
    assertThat(SignupProofOfWork.HEADER).isEqualTo("X-Awap-Signup-Proof");
  }

  @Test
  void aProofSatisfyingTheDifficultyIsRecognised() {
    SignupProofOfWork pow = new SignupProofOfWork(true, 4);
    byte[] digest = sha256("nonce:" + EMAIL);

    assertThat(pow.satisfies(digest)).isTrue();
    assertThat(SignupProofOfWork.leadingZeroBits(new byte[] {(byte) 0x80})).isZero();
    assertThat(SignupProofOfWork.leadingZeroBits(new byte[] {0x00, 0x0f})).isEqualTo(12);
    assertThat(SignupProofOfWork.leadingZeroBits(new byte[] {0x00, 0x00})).isEqualTo(16);
    assertThat(SignupProofOfWork.hex(new byte[] {0x01, 0x0a})).isEqualTo("010a");
  }

  @Test
  void anUnknownAlgorithmFailsLoudly() {
    assertThatThrownBy(() -> SignupProofOfWork.digest("NOPE-512", new byte[] {1}))
        .isInstanceOf(IllegalStateException.class)
        .hasMessageContaining("NOPE-512");
  }

  private static String mine(String email, int bits) {
    for (int i = 0; ; i++) {
      String candidate = "n" + i;
      if (SignupProofOfWork.leadingZeroBits(sha256(candidate + ":" + email)) >= bits) {
        return candidate;
      }
    }
  }

  private static byte[] sha256(String value) {
    try {
      return MessageDigest.getInstance("SHA-256").digest(value.getBytes(StandardCharsets.UTF_8));
    } catch (Exception e) {
      throw new IllegalStateException(e);
    }
  }
}
