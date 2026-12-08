package com.awap.common.knowledge;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import org.junit.jupiter.api.Test;

/** Deterministic lexical vectors and PII redaction (issue #435). */
class KnowledgeVectorizerTest {

  @Test
  void vectorsAreDeterministicNormalizedAndDimensioned() {
    HashedBagOfWordsVectorizer provider = new HashedBagOfWordsVectorizer(64);

    float[] first = provider.vectorize("Annual leave policy");
    float[] second = provider.vectorize("Annual leave policy");
    float[] different = provider.vectorize("Expense reimbursement");

    assertThat(first).isEqualTo(second).hasSize(64);
    assertThat(first).isNotEqualTo(different);
    double norm = 0.0;
    for (float value : first) {
      norm += value * value;
    }
    assertThat(Math.sqrt(norm)).isCloseTo(1.0, within(0.0001));
    assertThat(provider.id()).isEqualTo(HashedBagOfWordsVectorizer.ID);
    assertThat(provider.id()).isEqualTo("local-hashed-bow");
    assertThat(provider.version()).isEqualTo("v1");
    assertThat(provider.dimensions()).isEqualTo(64);
  }

  @Test
  void nonTokenTextProducesAZeroVector() {
    float[] vector = new HashedBagOfWordsVectorizer(32).vectorize("!!!");

    assertThat(vector).containsOnly(0.0f);
  }

  @Test
  void invalidVectorizerInputAndDimensionsAreRejected() {
    assertThatThrownBy(() -> new HashedBagOfWordsVectorizer(8))
        .isInstanceOf(IllegalArgumentException.class)
        .hasMessageContaining("dimensions");
    assertThatThrownBy(() -> new HashedBagOfWordsVectorizer(5_000))
        .isInstanceOf(IllegalArgumentException.class)
        .hasMessageContaining("dimensions");
    assertThatThrownBy(() -> new HashedBagOfWordsVectorizer(64).vectorize(" "))
        .isInstanceOf(IllegalArgumentException.class)
        .hasMessageContaining("blank");
    assertThatThrownBy(() -> new HashedBagOfWordsVectorizer(64).vectorize(null))
        .isInstanceOf(IllegalArgumentException.class);
  }

  @Test
  void piiRedactionMasksEmailsAndPhones() {
    KnowledgePiiRedactor redactor = new KnowledgePiiRedactor();
    String text = "Email jane@example.com or call +905551112233.";

    String redacted = redactor.redact(text);

    assertThat(redacted).contains("[email]").contains("[phone]").doesNotContain("jane@example.com");
    assertThat(redactor.containsPii(text)).isTrue();
    assertThat(redactor.containsPii("plain policy text")).isFalse();
    assertThat(redactor.redact(null)).isEmpty();
    assertThat(redactor.redact("")).isEmpty();
    assertThat(redactor.containsPii(null)).isFalse();
  }

  private static org.assertj.core.data.Offset<Double> within(double value) {
    return org.assertj.core.data.Offset.offset(value);
  }
}
