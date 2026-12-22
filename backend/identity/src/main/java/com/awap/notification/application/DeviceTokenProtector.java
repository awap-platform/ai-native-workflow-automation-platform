package com.awap.notification.application;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.security.SecureRandom;
import java.util.Base64;
import java.util.HexFormat;
import javax.crypto.Cipher;
import javax.crypto.spec.GCMParameterSpec;
import javax.crypto.spec.SecretKeySpec;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

/** Protects device tokens at rest with AES-256-GCM. The key is configuration, never logged. */
@Component
public class DeviceTokenProtector {

  private static final int IV_BYTES = 12;
  private static final int TAG_BITS = 128;

  private final SecretKeySpec key;
  private final SecureRandom random = new SecureRandom();

  @Autowired
  public DeviceTokenProtector(
      @Value("${awap.notification.device-token-key:dev-device-token-key-change-me}")
          String keyMaterial) {
    byte[] digest = sha256(keyMaterial == null ? "" : keyMaterial);
    this.key = new SecretKeySpec(digest, "AES");
  }

  public String protect(String token) {
    try {
      byte[] iv = new byte[IV_BYTES];
      random.nextBytes(iv);
      Cipher cipher = Cipher.getInstance("AES/GCM/NoPadding");
      cipher.init(Cipher.ENCRYPT_MODE, key, new GCMParameterSpec(TAG_BITS, iv));
      byte[] ciphertext = cipher.doFinal(token.getBytes(StandardCharsets.UTF_8));
      byte[] combined = new byte[iv.length + ciphertext.length];
      System.arraycopy(iv, 0, combined, 0, iv.length);
      System.arraycopy(ciphertext, 0, combined, iv.length, ciphertext.length);
      return Base64.getUrlEncoder().withoutPadding().encodeToString(combined);
    } catch (Exception ex) {
      throw new IllegalStateException("Device token encryption is unavailable.", ex);
    }
  }

  public String unprotect(String protectedToken) {
    try {
      byte[] combined = Base64.getUrlDecoder().decode(protectedToken);
      byte[] iv = new byte[IV_BYTES];
      byte[] ciphertext = new byte[combined.length - IV_BYTES];
      System.arraycopy(combined, 0, iv, 0, IV_BYTES);
      System.arraycopy(combined, IV_BYTES, ciphertext, 0, ciphertext.length);
      Cipher cipher = Cipher.getInstance("AES/GCM/NoPadding");
      cipher.init(Cipher.DECRYPT_MODE, key, new GCMParameterSpec(TAG_BITS, iv));
      return new String(cipher.doFinal(ciphertext), StandardCharsets.UTF_8);
    } catch (Exception ex) {
      throw new IllegalStateException("Stored device token could not be decrypted.", ex);
    }
  }

  static String hashToken(String token) {
    return HexFormat.of().formatHex(sha256(token));
  }

  private static byte[] sha256(String value) {
    try {
      return MessageDigest.getInstance("SHA-256").digest(value.getBytes(StandardCharsets.UTF_8));
    } catch (NoSuchAlgorithmException ex) {
      throw new IllegalStateException("SHA-256 is not available", ex);
    }
  }
}
