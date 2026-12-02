package com.awap.workflow.application;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.awap.common.api.AwapException;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import java.util.Map;
import org.junit.jupiter.api.Test;

/** Verifies the SpEL sandbox: forbidden patterns, parsing and read-only evaluation. */
class SpelExpressionServiceTest {

  private final SpelExpressionService service = new SpelExpressionService();

  @Test
  void rejectsNullAndBlankQuietly() {
    service.validate(null);
    service.validate("   ");
    assertThat(service.problems(null)).isEmpty();
    assertThat(service.problems("   ")).isEmpty();
  }

  @Test
  void rejectsForbiddenPatterns() {
    for (String expression :
        new String[] {
          "T(java.lang.Runtime).getRuntime().exec('id')",
          "new java.lang.ProcessBuilder('sh')",
          "T(java.lang.System)",
          "'x'.getClass()",
          "T(ProcessBuilder)"
        }) {
      assertThatThrownBy(() -> service.validate(expression)).isInstanceOf(AwapException.class);
    }
  }

  @Test
  void reportsEveryForbiddenPatternWithAFieldLevelMessage() {
    assertThat(service.problems("T(java.lang.Math).random()"))
        .containsExactly("Expression contains a forbidden pattern: T(");
    assertThat(service.problems("T(java.lang.System).getProperty('user.dir')"))
        .containsExactly(
            "Expression contains a forbidden pattern: T(",
            "Expression contains a forbidden pattern: System");
    assertThat(service.problems("System.exit(0)"))
        .containsExactly("Expression contains a forbidden pattern: System");
  }

  @Test
  void rejectsInvalidExpression() {
    assertThatThrownBy(() -> service.validate("1 +")).isInstanceOf(AwapException.class);
    assertThat(service.problems("1 +")).containsExactly("Expression is invalid.");
  }

  @Test
  void rejectsExpressionsLongerThanTheSharedLimit() {
    String tooLong = "#amount > " + "1".repeat(SpelExpressionService.MAX_EXPRESSION_LENGTH);

    assertThat(service.problems(tooLong))
        .containsExactly(
            "Expression exceeds the maximum length of "
                + SpelExpressionService.MAX_EXPRESSION_LENGTH
                + " characters.");
    assertThatThrownBy(() -> service.validate(tooLong))
        .isInstanceOf(AwapException.class)
        .hasMessageContaining("maximum length");
  }

  @Test
  void acceptsExpressionExactlyAtTheLimit() {
    String atLimit = "a".repeat(SpelExpressionService.MAX_EXPRESSION_LENGTH);

    assertThat(service.problems(atLimit)).isEmpty();
  }

  @Test
  void evaluatesVariableComparison() {
    Object result = service.evaluate("#amount > 100", Map.of("amount", 250));
    assertThat(result).isEqualTo(Boolean.TRUE);
  }

  @Test
  void evaluatesAgainstRootObject() {
    record Payload(int amount) {}

    Object result = service.evaluate("amount * 2", new Payload(21));
    assertThat(result).isEqualTo(42);
  }

  @Test
  void evaluatesArithmeticAcrossVariables() {
    Object result = service.evaluate("#a + #b", Map.of("a", 2, "b", 3));
    assertThat(result).isEqualTo(5);
  }

  @Test
  void evaluatesWhitelistedFunctionsOnly() {
    assertThat(service.evaluate("#fn.upper(#name)", Map.of("name", "ada"))).isEqualTo("ADA");
    assertThat(service.evaluate("#fn.coalesce(#missing, 'fallback')", Map.of()))
        .isEqualTo("fallback");
    assertThatThrownBy(() -> service.evaluate("#fn.evil()", Map.of()))
        .isInstanceOf(AwapException.class);
  }

  @Test
  void evaluationRunsTheSameSafetyValidationAsPublishTime() {
    for (String expression :
        new String[] {
          "T(java.lang.Runtime).getRuntime().exec('id')",
          "new java.io.File('/etc/passwd')",
          "#root.getClass()",
          "''.class.forName('java.lang.Runtime')"
        }) {
      assertThatThrownBy(() -> service.evaluate(expression, Map.of()))
          .isInstanceOf(AwapException.class)
          .hasMessageContaining("forbidden pattern");
    }
  }

  @Test
  void rejectsDeeplyNestedExpressions() {
    String nested =
        "(".repeat(SpelExpressionService.MAX_NESTING_DEPTH + 1)
            + "1"
            + ")".repeat(SpelExpressionService.MAX_NESTING_DEPTH + 1);

    assertThat(service.problems(nested))
        .containsExactly(
            "Expression exceeds the maximum nesting depth of "
                + SpelExpressionService.MAX_NESTING_DEPTH
                + ".");
  }

  @Test
  void rejectsTooManyIdentifiers() {
    String many = "1+" + "#a+".repeat(SpelExpressionService.MAX_IDENTIFIERS + 1) + "1";

    assertThat(service.problems(many))
        .containsExactly(
            "Expression exceeds the maximum identifier count of "
                + SpelExpressionService.MAX_IDENTIFIERS
                + ".");
  }

  @Test
  void rejectsNonPrimitiveVariables() {
    assertThatThrownBy(() -> service.evaluate("#payload", Map.of("payload", new Object())))
        .isInstanceOf(AwapException.class)
        .hasMessageContaining("must be a JSON primitive");
  }

  @Test
  void blankExpressionIsAnUnconditionalTransition() {
    assertThat(service.evaluate("", Map.of())).isEqualTo(Boolean.TRUE);
    assertThat(service.evaluate("   ", new Object())).isEqualTo(Boolean.TRUE);
  }

  @Test
  void assignmentIsRejectedByTheReadOnlyContext() {
    assertThatThrownBy(() -> service.evaluate("#a = 1", Map.of("a", 0)))
        .isInstanceOf(AwapException.class)
        .hasMessageContaining("evaluation failed");
  }

  @Test
  void parsedExpressionIsCachedAcrossEvaluations() {
    SpelExpressionService cached = new SpelExpressionService(new SimpleMeterRegistry());

    for (int index = 0; index < 10; index++) {
      assertThat(cached.evaluate("#amount > 100", Map.of("amount", 101))).isEqualTo(Boolean.TRUE);
    }

    assertThat(cached.parseCount()).isEqualTo(1);
    assertThat(cached.cachedExpressionCount()).isEqualTo(1);
  }

  @Test
  void executorIsBounded() {
    assertThat(SpelExpressionService.executorThreads()).isEqualTo(8);
    assertThat(SpelExpressionService.executorQueueCapacity()).isEqualTo(64);
  }

  @Test
  void legacyInvalidExpressionIsRejectedAtRuntimeAndCounted() {
    SimpleMeterRegistry registry = new SimpleMeterRegistry();
    SpelExpressionService guarded = new SpelExpressionService(registry);

    assertThatThrownBy(() -> guarded.evaluate("T(java.lang.Runtime)", Map.of()))
        .isInstanceOf(AwapException.class);
    assertThat(
            registry.counter("awap_expression_rejected_total", "reason", "legacy_invalid").count())
        .isEqualTo(1.0);
  }
}
