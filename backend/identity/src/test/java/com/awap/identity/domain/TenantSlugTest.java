package com.awap.identity.domain;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import org.junit.jupiter.api.Test;

/** Slug rules for public signup (issue #424). */
class TenantSlugTest {

  @Test
  void acceptsAndNormalisesAValidSlug() {
    assertThat(TenantSlug.normalise("  Acme-Corp  ")).isEqualTo("acme-corp");
    assertThat(TenantSlug.normalise("abc")).isEqualTo("abc");
    assertThat(TenantSlug.normalise("a1-b2-c3")).isEqualTo("a1-b2-c3");
    assertThat(TenantSlug.isValid("acme-corp")).isTrue();
  }

  @Test
  void rejectsAnEmptySlug() {
    assertThatThrownBy(() -> TenantSlug.normalise(null))
        .isInstanceOf(TenantSlug.Invalid.class)
        .extracting(e -> ((TenantSlug.Invalid) e).violation())
        .isEqualTo(TenantSlug.Violation.EMPTY);
    assertThatThrownBy(() -> TenantSlug.normalise("   "))
        .isInstanceOf(TenantSlug.Invalid.class)
        .extracting(e -> ((TenantSlug.Invalid) e).violation())
        .isEqualTo(TenantSlug.Violation.EMPTY);
  }

  @Test
  void rejectsTooShortAndTooLongSlugs() {
    assertThatThrownBy(() -> TenantSlug.normalise("ab"))
        .extracting(e -> ((TenantSlug.Invalid) e).violation())
        .isEqualTo(TenantSlug.Violation.TOO_SHORT);
    assertThatThrownBy(() -> TenantSlug.normalise("a".repeat(41)))
        .extracting(e -> ((TenantSlug.Invalid) e).violation())
        .isEqualTo(TenantSlug.Violation.TOO_LONG);
    assertThat(TenantSlug.normalise("a".repeat(40))).hasSize(40);
  }

  @Test
  void rejectsWrongCharactersAndBadEdges() {
    for (String candidate :
        new String[] {"acme_corp", "acme.corp", "acme corp", "-acme-", "acme-"}) {
      assertThatThrownBy(() -> TenantSlug.normalise(candidate))
          .as(candidate)
          .isInstanceOf(TenantSlug.Invalid.class)
          .extracting(e -> ((TenantSlug.Invalid) e).violation())
          .isEqualTo(TenantSlug.Violation.INVALID_FORMAT);
    }
    assertThat(TenantSlug.isValid("acme corp")).isFalse();
  }

  @Test
  void rejectsReservedInfrastructureNames() {
    assertThatThrownBy(() -> TenantSlug.normalise("admin"))
        .isInstanceOf(TenantSlug.Invalid.class)
        .hasMessageContaining("reserved")
        .extracting(e -> ((TenantSlug.Invalid) e).violation())
        .isEqualTo(TenantSlug.Violation.RESERVED);
    for (String reserved : new String[] {"api", "www", "app", "billing", "awap", "internal"}) {
      assertThat(TenantSlug.RESERVED).contains(reserved);
      assertThat(TenantSlug.isValid(reserved)).isFalse();
    }
  }

  @Test
  void aReservedNameWithASuffixIsAllowed() {
    assertThat(TenantSlug.normalise("admin-tools")).isEqualTo("admin-tools");
    assertThat(TenantSlug.normalise("awap-local")).isEqualTo("awap-local");
  }
}
