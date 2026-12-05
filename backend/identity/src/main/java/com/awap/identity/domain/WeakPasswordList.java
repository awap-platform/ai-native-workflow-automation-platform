package com.awap.identity.domain;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.util.Collection;
import java.util.LinkedHashSet;
import java.util.Locale;
import java.util.Objects;
import java.util.Set;

/**
 * Bundled list of the most commonly used passwords (issue #422).
 *
 * <p>The list is the {@code 10k-most-common.txt} word list from SecLists (MIT licensed, see {@code
 * docs/password-policy.md}), shipped as a classpath resource so the policy has no network
 * dependency and a rejection is deterministic. Entries are compared case-insensitively after
 * trimming; the clear-text candidate is never stored or logged.
 *
 * <p>A missing or empty resource is a packaging error, not a runtime condition: the loader fails
 * loudly instead of silently disabling the check.
 */
public final class WeakPasswordList {

  /** Classpath location of the bundled list. */
  public static final String RESOURCE = "/security/weak-passwords.txt";

  private final Set<String> entries;

  private WeakPasswordList(Set<String> entries) {
    this.entries = Set.copyOf(entries);
  }

  /** Loads the bundled list from the classpath. */
  public static WeakPasswordList loadDefault() {
    return load(WeakPasswordList.class.getResourceAsStream(RESOURCE), RESOURCE);
  }

  /** Loads a list from an input stream; the stream is closed. */
  public static WeakPasswordList load(InputStream stream, String source) {
    if (stream == null) {
      throw new IllegalStateException(
          "Weak password list is missing from the classpath: " + source);
    }
    Set<String> entries = new LinkedHashSet<>();
    try (BufferedReader reader =
        new BufferedReader(new InputStreamReader(stream, StandardCharsets.UTF_8))) {
      String line;
      while ((line = reader.readLine()) != null) {
        String normalized = normalize(line);
        if (!normalized.isEmpty()) {
          entries.add(normalized);
        }
      }
    } catch (IOException ex) {
      throw new IllegalStateException("Could not read the weak password list: " + source, ex);
    }
    if (entries.isEmpty()) {
      throw new IllegalStateException("Weak password list is empty: " + source);
    }
    return new WeakPasswordList(entries);
  }

  /**
   * Builds a list from explicit entries; used by tests and by callers with a tenant-specific list.
   */
  public static WeakPasswordList of(Collection<String> values) {
    Objects.requireNonNull(values, "values");
    Set<String> entries = new LinkedHashSet<>();
    for (String value : values) {
      String normalized = normalize(value);
      if (!normalized.isEmpty()) {
        entries.add(normalized);
      }
    }
    return new WeakPasswordList(entries);
  }

  /** True when the candidate equals a listed password, ignoring case and surrounding blanks. */
  public boolean contains(String password) {
    return password != null && entries.contains(normalize(password));
  }

  /** Number of loaded entries, reported by {@code GET /api/v1/auth/password-policy}. */
  public int size() {
    return entries.size();
  }

  private static String normalize(String value) {
    return value == null ? "" : value.trim().toLowerCase(Locale.ROOT);
  }
}
