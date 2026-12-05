package com.awap.identity.application;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

/**
 * Optional proof-of-work challenge for public signup (issue #424).
 *
 * <p>Off by default. When {@code awap.tenant-signup.proof-of-work.enabled=true} the client must
 * send {@code X-Awap-Signup-Proof: <nonce>} with a nonce whose {@code sha256(nonce + ":" + email)}
 * starts with {@code difficulty} zero bits, which makes scripted signup measurably expensive
 * without shipping a third-party CAPTCHA.
 */
@Component
public class SignupProofOfWork {

  public static final String HEADER = "X-Awap-Signup-Proof";

  private final boolean enabled;
  private final int difficultyBits;

  public SignupProofOfWork(
      @Value("${awap.tenant-signup.proof-of-work.enabled:false}") boolean enabled,
      @Value("${awap.tenant-signup.proof-of-work.difficulty-bits:20}") int difficultyBits) {
    this.enabled = enabled;
    this.difficultyBits = Math.max(0, Math.min(30, difficultyBits));
  }

  public boolean isEnabled() {
    return enabled;
  }

  public int difficultyBits() {
    return difficultyBits;
  }

  /** Verifies the submitted proof; always true when the challenge is disabled. */
  public boolean verify(String email, String nonce) {
    if (!enabled) {
      return true;
    }
    if (nonce == null || nonce.isBlank() || email == null) {
      return false;
    }
    byte[] digest = sha256(nonce.trim() + ":" + email.trim().toLowerCase(java.util.Locale.ROOT));
    return leadingZeroBits(digest) >= difficultyBits;
  }

  /** Checks a raw digest against the configured difficulty; package-private for the tests. */
  boolean satisfies(byte[] digest) {
    return leadingZeroBits(digest) >= difficultyBits;
  }

  static int leadingZeroBits(byte[] digest) {
    int bits = 0;
    for (byte value : digest) {
      int current = value & 0xFF;
      if (current == 0) {
        bits += 8;
        continue;
      }
      bits += Integer.numberOfLeadingZeros(current) - 24;
      break;
    }
    return bits;
  }

  static byte[] sha256(String value) {
    return digest("SHA-256", value.getBytes(StandardCharsets.UTF_8));
  }

  /** Extracted so the unreachable-in-practice "unknown algorithm" path stays testable. */
  static byte[] digest(String algorithm, byte[] input) {
    try {
      return MessageDigest.getInstance(algorithm).digest(input);
    } catch (NoSuchAlgorithmException e) {
      throw new IllegalStateException("The JVM must ship " + algorithm + ".", e);
    }
  }

  static String hex(byte[] bytes) {
    return HexFormat.of().formatHex(bytes);
  }
}
