package com.awap.workflow.application;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.assertj.core.api.Assertions.catchThrowable;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import com.awap.common.api.AwapException;
import com.awap.common.api.ErrorCode;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.springframework.expression.EvaluationContext;
import org.springframework.expression.Expression;
import org.springframework.expression.spel.support.SimpleEvaluationContext;

/**
 * Verifies the SpEL sandbox: forbidden patterns, parsing and read-only evaluation.
 *
 * <p>The timing-sensitive tests use a latch-driven evaluator instead of sleeping: the evaluator
 * signals that it started and then blocks until the test releases it, so the interrupt (or the
 * timeout) is guaranteed to arrive while the evaluation is in flight. A hang therefore fails on the
 * class-level timeout instead of on a machine-speed assumption.
 */
@Timeout(5)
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
    IllegalStateException failure = new IllegalStateException("boom");
    when(broken.getValue(any(EvaluationContext.class))).thenThrow(failure);
    EvaluationContext context = SimpleEvaluationContext.forReadOnlyDataBinding().build();

    assertThatThrownBy(() -> service.evaluateWithTimeout(broken, context))
        .isInstanceOf(AwapException.class)
        .hasMessageContaining("evaluation failed")
        .hasCause(failure);
  }

  /**
   * Interrupt mid-evaluation: the caller is blocked in {@code future.get} while the evaluator sits
   * on its latch, so the interrupt cannot arrive before or after the evaluation window.
   */
  @Test
  void interruptedEvaluationIsMappedAndRestoresTheInterrupt() throws Exception {
    SpelExpressionService guarded = new SpelExpressionService(new SimpleMeterRegistry());
    CountDownLatch started = new CountDownLatch(1);
    CountDownLatch release = new CountDownLatch(1);
    CountDownLatch finished = new CountDownLatch(1);
    AtomicInteger invocations = new AtomicInteger();
    Expression blocking = blockingExpression(started, release, finished, invocations);
    ThreadPoolExecutor executor = dedicatedExecutor();
    Thread caller = Thread.currentThread();
    Thread interrupter =
        new Thread(
            () -> {
              awaitLatch(started);
              caller.interrupt();
            },
            "spel-interrupter");

    interrupter.start();
    try {
      Throwable thrown =
          catchThrowable(() -> guarded.evaluateWithTimeout(blocking, readOnlyContext(), executor));

      // 1. the failure is mapped to the shared error code, not a raw InterruptedException
      assertThat(thrown).isInstanceOf(AwapException.class);
      assertThat(((AwapException) thrown).errorCode()).isEqualTo(ErrorCode.VALIDATION_FAILED);
      assertThat(thrown).hasMessageContaining("interrupted");

      // 2. the calling thread keeps its interrupt status, so shutdown/cancellation is not swallowed
      assertThat(Thread.interrupted()).isTrue();
    } finally {
      release.countDown();
      interrupter.join(TimeUnit.SECONDS.toMillis(2));
    }

    // 3. the abandoned evaluation produced no result and left nothing behind in the cache
    assertThat(finished.await(2, TimeUnit.SECONDS)).isTrue();
    assertThat(invocations).hasValue(1);
    assertThat(guarded.cachedExpressionCount()).isZero();
    assertThat(guarded.evaluate("#amount > 100", Map.of("amount", 101))).isEqualTo(Boolean.TRUE);
    assertThat(guarded.cachedExpressionCount()).isEqualTo(1);
    awaitNoActiveEvaluations(executor);
  }

  @Test
  void interruptBeforeEvaluationFailsFastWithoutDispatching() {
    Expression neverEvaluated = mock(Expression.class);
    ThreadPoolExecutor executor = dedicatedExecutor();

    Thread.currentThread().interrupt();
    try {
      assertThatThrownBy(
              () -> service.evaluateWithTimeout(neverEvaluated, readOnlyContext(), executor))
          .isInstanceOf(AwapException.class)
          .hasMessageContaining("interrupted");
      assertThat(Thread.currentThread().isInterrupted()).isTrue();
    } finally {
      Thread.interrupted();
      executor.shutdownNow();
    }

    verifyNoInteractions(neverEvaluated);
    assertThat(executor.getTaskCount()).isZero();
  }

  @Test
  void interruptBeforeAPublicEvaluationLeavesNoCachedEntry() {
    SpelExpressionService guarded = new SpelExpressionService(new SimpleMeterRegistry());

    Thread.currentThread().interrupt();
    try {
      assertThatThrownBy(() -> guarded.evaluate("#amount > 100", Map.of("amount", 101)))
          .isInstanceOf(AwapException.class)
          .hasMessageContaining("interrupted");
      assertThat(Thread.interrupted()).isTrue();
    } finally {
      Thread.interrupted();
    }

    assertThat(guarded.cachedExpressionCount()).isZero();
    assertThat(guarded.parseCount()).isZero();
  }

  @Test
  void aCompletedEvaluationDoesNotSwallowTheNextInterrupt() {
    Expression quick = mock(Expression.class);
    when(quick.getValue(any(EvaluationContext.class))).thenReturn(Boolean.TRUE);
    EvaluationContext context = readOnlyContext();
    ThreadPoolExecutor executor = dedicatedExecutor();

    try {
      assertThat(service.evaluateWithTimeout(quick, context, executor)).isEqualTo(Boolean.TRUE);

      Thread.currentThread().interrupt();
      assertThatThrownBy(() -> service.evaluateWithTimeout(quick, context, executor))
          .isInstanceOf(AwapException.class)
          .hasMessageContaining("interrupted");
      assertThat(Thread.interrupted()).isTrue();
    } finally {
      Thread.interrupted();
      executor.shutdownNow();
    }
  }

  /** Re-entry path: a second interrupted call is mapped the same way after the flag is cleared. */
  @Test
  void twoInterruptsInARowAreBothMapped() throws Exception {
    SpelExpressionService guarded = new SpelExpressionService(new SimpleMeterRegistry());
    ThreadPoolExecutor executor = dedicatedExecutor();

    try {
      for (int attempt = 0; attempt < 2; attempt++) {
        CountDownLatch started = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        CountDownLatch finished = new CountDownLatch(1);
        Expression blocking = blockingExpression(started, release, finished, new AtomicInteger());
        Thread caller = Thread.currentThread();
        Thread interrupter =
            new Thread(
                () -> {
                  awaitLatch(started);
                  caller.interrupt();
                },
                "spel-interrupter-" + attempt);

        interrupter.start();
        try {
          assertThatThrownBy(
                  () -> guarded.evaluateWithTimeout(blocking, readOnlyContext(), executor))
              .isInstanceOf(AwapException.class)
              .hasMessageContaining("interrupted");
          assertThat(Thread.interrupted()).isTrue();
        } finally {
          release.countDown();
          interrupter.join(TimeUnit.SECONDS.toMillis(2));
        }
        assertThat(finished.await(2, TimeUnit.SECONDS)).isTrue();
      }
    } finally {
      Thread.interrupted();
      executor.shutdownNow();
    }

    awaitNoActiveEvaluations(executor);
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
    SpelExpressionService guarded = new SpelExpressionService(new SimpleMeterRegistry());
    CountDownLatch started = new CountDownLatch(1);
    CountDownLatch release = new CountDownLatch(1);
    CountDownLatch finished = new CountDownLatch(1);
    Expression slow = blockingExpression(started, release, finished, new AtomicInteger());
    ThreadPoolExecutor executor = dedicatedExecutor();

    // The counters are static and cumulative, so a leftover value from another test must not
    // satisfy the wait below; measure the delta for this evaluation instead.
    long abandonedBefore = SpelExpressionService.abandonedThreads();

    try {
      assertThatThrownBy(() -> guarded.evaluateWithTimeout(slow, readOnlyContext(), executor))
          .isInstanceOf(AwapException.class)
          .hasMessageContaining("timed out");
    } finally {
      release.countDown();
    }

    assertThat(finished.await(2, TimeUnit.SECONDS)).isTrue();
    awaitNoActiveEvaluations(executor);
    assertThat(SpelExpressionService.abandonedThreads()).isGreaterThan(abandonedBefore);
  }

  @Test
  void saturatedExecutorIsRejectedAsBusy() throws Exception {
    ThreadPoolExecutor executor =
        new ThreadPoolExecutor(
            1,
            1,
            0,
            TimeUnit.SECONDS,
            new ArrayBlockingQueue<>(1),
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

  /** An evaluator that signals its start and then blocks until the test releases it. */
  private static Expression blockingExpression(
      CountDownLatch started,
      CountDownLatch release,
      CountDownLatch finished,
      AtomicInteger invocations) {
    Expression expression = mock(Expression.class);
    when(expression.getValue(any(EvaluationContext.class)))
        .thenAnswer(
            invocation -> {
              invocations.incrementAndGet();
              started.countDown();
              try {
                release.await(2, TimeUnit.SECONDS);
              } catch (InterruptedException interrupted) {
                // The service cancels an abandoned evaluation; the worker keeps its own state.
                Thread.currentThread().interrupt();
              } finally {
                finished.countDown();
              }
              return Boolean.TRUE;
            });
    return expression;
  }

  /** Unshared pool: a saturation elsewhere in the suite cannot decide this test's outcome. */
  private static ThreadPoolExecutor dedicatedExecutor() {
    return new ThreadPoolExecutor(
        1,
        1,
        0,
        TimeUnit.SECONDS,
        new ArrayBlockingQueue<>(1),
        new ThreadPoolExecutor.AbortPolicy());
  }

  private static EvaluationContext readOnlyContext() {
    return SimpleEvaluationContext.forReadOnlyDataBinding().build();
  }

  private static void awaitLatch(CountDownLatch latch) {
    try {
      latch.await(2, TimeUnit.SECONDS);
    } catch (InterruptedException interrupted) {
      Thread.currentThread().interrupt();
    }
  }

  /** Waits for the abandoned task to leave the pool; no sleep, the wait is bounded and short. */
  private static void awaitNoActiveEvaluations(ThreadPoolExecutor executor) {
    long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(2);
    while ((executor.getActiveCount() > 0 || !executor.getQueue().isEmpty())
        && System.nanoTime() < deadline) {
      Thread.onSpinWait();
    }
    assertThat(executor.getActiveCount()).isZero();
    executor.shutdownNow();
  }
}
