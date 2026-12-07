package com.awap.workflow.application;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import com.awap.common.api.AwapException;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Test;
import org.springframework.expression.EvaluationContext;
import org.springframework.expression.Expression;
import org.springframework.expression.spel.support.SimpleEvaluationContext;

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
  void whitelistedFunctionEdgeCasesAreCovered() {
    assertThat(service.evaluate("#fn.upper(null)", Map.of())).isEqualTo("");
    assertThat(service.evaluate("#fn.lower(null)", Map.of())).isEqualTo("");
    assertThat(service.evaluate("#fn.upper('Ada')", Map.of())).isEqualTo("ADA");
    assertThat(service.evaluate("#fn.lower('Ada')", Map.of())).isEqualTo("ada");
    assertThat(service.evaluate("#fn.coalesce(null, 'fallback')", Map.of())).isEqualTo("fallback");
    assertThat(service.evaluate("#fn.coalesce('value', 'fallback')", Map.of())).isEqualTo("value");
    assertThat(service.evaluate("#fn.abs(null)", Map.of())).isEqualTo(0);
    assertThat(service.evaluate("#fn.abs(-2.5)", Map.of())).isEqualTo(2.5);
    assertThat(service.evaluate("#fn.abs(-3L)", Map.of())).isEqualTo(3L);
    assertThat(service.evaluate("#fn.abs(-4)", Map.of())).isEqualTo(4);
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
  void characterAndEnumVariablesAreAllowed() {
    assertThat(service.evaluate("#value", Map.of("value", 'a'))).isEqualTo('a');
    assertThat(service.evaluate("#value", Map.of("value", Thread.State.NEW)))
        .isEqualTo(Thread.State.NEW);
  }

  @Test
  void runtimeFailuresAreMappedToValidationFailed() {
    Expression broken = mock(Expression.class);
    when(broken.getValue(any(EvaluationContext.class)))
        .thenThrow(new IllegalStateException("boom"));
    EvaluationContext context = SimpleEvaluationContext.forReadOnlyDataBinding().build();

    assertThatThrownBy(() -> service.evaluateWithTimeout(broken, context))
        .isInstanceOf(AwapException.class)
        .hasMessageContaining("evaluation failed");
  }

  @Test
  void interruptedEvaluationIsMappedAndRestoresTheInterrupt() throws Exception {
    Expression slow = mock(Expression.class);
    when(slow.getValue(any(EvaluationContext.class)))
        .thenAnswer(
            invocation -> {
              Thread.sleep(500);
              return Boolean.TRUE;
            });
    EvaluationContext context = SimpleEvaluationContext.forReadOnlyDataBinding().build();

    // Raise the interrupt before the call. The evaluation budget is 100 ms, so an
    // interrupt from another thread races future.get and the timeout wins on a
    // loaded runner; setting the flag here exercises the same catch block
    // deterministically.
    Thread.currentThread().interrupt();
    try {
      assertThatThrownBy(() -> service.evaluateWithTimeout(slow, context))
          .isInstanceOf(AwapException.class)
          .hasMessageContaining("interrupted");
    } finally {
      Thread.interrupted();
    }

    long deadline = System.currentTimeMillis() + 2_000;
    while (SpelExpressionService.activeThreads() > 0 && System.currentTimeMillis() < deadline) {
      Thread.sleep(25);
    }
    assertThat(SpelExpressionService.activeThreads()).isZero();
  }

  @Test
  void bracketAndBraceNestingIsMeasured() {
    assertThat(service.problems("[1,2]")).doesNotContain("Expression exceeds the maximum nesting");
    assertThat(service.problems("{'a':1}"))
        .doesNotContain("Expression exceeds the maximum nesting");
  }

  @Test
  void recursivePrimitiveContainersAreAllowed() {
    Object result =
        service.evaluate("#value", Map.of("value", Map.of("nested", List.of(1, "two", true))));

    assertThat(result).isInstanceOf(Map.class);
  }

  @Test
  void slowEvaluationTimesOutAndTracksTheAbandonedTask() throws Exception {
    Expression slow = mock(Expression.class);
    when(slow.getValue(any(EvaluationContext.class)))
        .thenAnswer(
            invocation -> {
              Thread.sleep(300);
              return Boolean.TRUE;
            });
    EvaluationContext context = SimpleEvaluationContext.forReadOnlyDataBinding().build();

    // The counters are static and cumulative, so a leftover value from another test must not
    // satisfy the wait below; measure the delta for this evaluation instead.
    long abandonedBefore = SpelExpressionService.abandonedThreads();

    assertThatThrownBy(() -> service.evaluateWithTimeout(slow, context))
        .isInstanceOf(AwapException.class)
        .hasMessageContaining("timed out");

    long deadline = System.currentTimeMillis() + 2_000;
    while ((SpelExpressionService.abandonedThreads() <= abandonedBefore
            || SpelExpressionService.activeThreads() != 0)
        && System.currentTimeMillis() < deadline) {
      Thread.sleep(25);
    }
    assertThat(SpelExpressionService.abandonedThreads()).isGreaterThan(abandonedBefore);
    assertThat(SpelExpressionService.activeThreads()).isZero();
  }

  @Test
  void saturatedExecutorIsRejectedAsBusy() throws Exception {
    ThreadPoolExecutor executor =
        new ThreadPoolExecutor(
            1,
            1,
            0,
            TimeUnit.SECONDS,
            new java.util.concurrent.ArrayBlockingQueue<>(1),
            new ThreadPoolExecutor.AbortPolicy());
    CountDownLatch release = new CountDownLatch(1);
    Expression quick = mock(Expression.class);
    when(quick.getValue(any(EvaluationContext.class))).thenReturn(Boolean.TRUE);
    EvaluationContext context = SimpleEvaluationContext.forReadOnlyDataBinding().build();
    executor.submit(
        () -> {
          release.await();
          return null;
        });
    executor.submit(
        () -> {
          release.await();
          return null;
        });
    try {
      assertThatThrownBy(() -> service.evaluateWithTimeout(quick, context, executor))
          .isInstanceOf(AwapException.class)
          .hasMessageContaining("capacity is exhausted");
    } finally {
      release.countDown();
      executor.shutdownNow();
      executor.awaitTermination(2, TimeUnit.SECONDS);
    }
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
