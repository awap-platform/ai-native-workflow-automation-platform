package com.awap.identity.testsupport;

import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.KeyStore;
import java.security.PrivateKey;
import java.security.cert.X509Certificate;
import java.util.Base64;
import java.util.Comparator;
import java.util.stream.Stream;

/**
 * Test-only key material generated with the JDK keytool at test runtime, so no private key is ever
 * committed to the repository.
 */
public final class TestCertificates {

  private static volatile KeyMaterial cached;

  private TestCertificates() {}

  public record KeyMaterial(PrivateKey privateKey, X509Certificate certificate, String pem) {}

  public static KeyMaterial selfSigned() {
    KeyMaterial material = cached;
    if (material != null) {
      return material;
    }
    synchronized (TestCertificates.class) {
      if (cached == null) {
        cached = generate();
      }
      return cached;
    }
  }

  private static KeyMaterial generate() {
    Path directory = null;
    try {
      directory = Files.createTempDirectory("awap-sso-test-");
      Path keystore = directory.resolve("idp.p12");
      String keytool = Path.of(System.getProperty("java.home"), "bin", "keytool").toString();
      Process process =
          new ProcessBuilder(
                  keytool,
                  "-genkeypair",
                  "-alias",
                  "idp",
                  "-keyalg",
                  "RSA",
                  "-keysize",
                  "2048",
                  "-dname",
                  "CN=idp.test",
                  "-storetype",
                  "PKCS12",
                  "-keystore",
                  keystore.toString(),
                  "-storepass",
                  "changeit",
                  "-keypass",
                  "changeit",
                  "-validity",
                  "3650")
              .redirectErrorStream(true)
              .start();
      int exit = process.waitFor();
      if (exit != 0) {
        throw new IllegalStateException(
            "keytool failed: " + new String(process.getInputStream().readAllBytes()));
      }
      KeyStore store = KeyStore.getInstance("PKCS12");
      try (InputStream input = Files.newInputStream(keystore)) {
        store.load(input, "changeit".toCharArray());
      }
      PrivateKey key = (PrivateKey) store.getKey("idp", "changeit".toCharArray());
      X509Certificate certificate = (X509Certificate) store.getCertificate("idp");
      String pem =
          "-----BEGIN CERTIFICATE-----\n"
              + Base64.getMimeEncoder(64, "\n".getBytes()).encodeToString(certificate.getEncoded())
              + "\n-----END CERTIFICATE-----\n";
      return new KeyMaterial(key, certificate, pem);
    } catch (Exception ex) {
      throw new IllegalStateException("Unable to generate test certificate", ex);
    } finally {
      if (directory != null) {
        try (Stream<Path> paths = Files.walk(directory)) {
          paths.sorted(Comparator.reverseOrder()).forEach(path -> path.toFile().delete());
        } catch (Exception ignored) {
          // best effort cleanup
        }
      }
    }
  }
}
