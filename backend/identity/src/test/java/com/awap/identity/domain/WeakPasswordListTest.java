package com.awap.identity.domain;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.io.ByteArrayInputStream;
import java.nio.charset.StandardCharsets;
import java.time.LocalDate;
import java.util.Set;
import org.junit.jupiter.api.Test;

/** Provenance, checksum and staleness of the bundled weak-password list (issue 533). */
class WeakPasswordListTest {

  private static ByteArrayInputStream stream(String text) {
    return new ByteArrayInputStream(text.getBytes(StandardCharsets.UTF_8));
  }

  @Test
  void headerLinesAreProvenanceAndNeverEntries() {
    WeakPasswordList list =
        WeakPasswordList.load(
            stream(
                """
                # source: SecLists 10k-most-common.txt (MIT)
                # retrieved: 2026-12-11
                password
                123456
                """),
            "test");

    assertThat(list.size()).isEqualTo(2);
    assertThat(list.contains("password")).isTrue();
    assertThat(list.contains("# source: SecLists 10k-most-common.txt (MIT)")).isFalse();
    assertThat(list.retrieved()).contains(LocalDate.of(2026, 12, 11));
  }

  @Test
  void thebundledListPassesItsOwnChecksum() {
    WeakPasswordList list = WeakPasswordList.loadDefault();

    assertThat(list.size()).isGreaterThan(9_000);
    assertThat(list.retrieved()).isPresent();
    assertThat(WeakPasswordList.canonicalSha256(Set.of("a", "b")))
        .isEqualTo(WeakPasswordList.canonicalSha256(Set.of("b", "a")));
  }

  @Test
  void aTamperedListFailsTheChecksum() {
    String expected = WeakPasswordList.canonicalSha256(Set.of("password", "123456"));

    assertThatThrownBy(
            () ->
                WeakPasswordList.load(stream("password\n123456\nletmein\n"), "test-list", expected))
        .isInstanceOf(IllegalStateException.class)
        .hasMessageContaining("checksum mismatch");
  }

  @Test
  void aMatchingChecksumLoadsTheList() {
    String expected = WeakPasswordList.canonicalSha256(Set.of("password", "123456"));

    WeakPasswordList list =
        WeakPasswordList.load(stream("password\n123456\n"), "test-list", expected);

    assertThat(list.size()).isEqualTo(2);
  }

  @Test
  void aListWithoutAProvenanceHeaderHasNoRetrievalDate() {
    WeakPasswordList list = WeakPasswordList.load(stream("password\n"), "test");

    assertThat(list.retrieved()).isEmpty();
  }

  @Test
  void anUnparsableRetrievalDateIsIgnored() {
    WeakPasswordList list =
        WeakPasswordList.load(stream("# retrieved: not-a-date\npassword\n"), "test");

    assertThat(list.retrieved()).isEmpty();
  }

  @Test
  void aStaleListWarnsWithoutFailing() {
    WeakPasswordList list =
        WeakPasswordList.load(stream("# retrieved: 2020-01-01\npassword\n"), "test");

    list.warnWhenStale(LocalDate.of(2026, 12, 11));

    assertThat(list.contains("password")).isTrue();
  }

  @Test
  void aFreshListAndAListWithoutADateStayQuiet() {
    WeakPasswordList fresh =
        WeakPasswordList.load(stream("# retrieved: 2026-12-01\npassword\n"), "test");
    fresh.warnWhenStale(LocalDate.of(2026, 12, 11));

    WeakPasswordList undated = WeakPasswordList.load(stream("password\n"), "test");
    undated.warnWhenStale(LocalDate.of(2026, 12, 11));

    assertThat(fresh.size()).isEqualTo(1);
    assertThat(undated.size()).isEqualTo(1);
  }

  @Test
  void aMissingOrEmptyListingIsAPackagingError() {
    assertThatThrownBy(() -> WeakPasswordList.load(null, "absent"))
        .isInstanceOf(IllegalStateException.class)
        .hasMessageContaining("missing from the classpath");

    assertThatThrownBy(() -> WeakPasswordList.load(stream("# only a header\n"), "empty"))
        .isInstanceOf(IllegalStateException.class)
        .hasMessageContaining("empty");
  }

  @Test
  void anInputThatFailsMidReadIsAnIllegalState() {
    java.io.InputStream failing =
        new java.io.InputStream() {
          @Override
          public int read() throws java.io.IOException {
            throw new java.io.IOException("disk went away");
          }
        };

    assertThatThrownBy(() -> WeakPasswordList.load(failing, "broken"))
        .isInstanceOf(IllegalStateException.class)
        .hasMessageContaining("Could not read the weak password list");
  }

  @Test
  void anEmptyChecksumResourceIsAMismatchNotASilentPass() {
    assertThatThrownBy(() -> WeakPasswordList.load(stream("password\n"), "test", " "))
        .isInstanceOf(IllegalStateException.class)
        .hasMessageContaining("checksum mismatch");
  }
}
