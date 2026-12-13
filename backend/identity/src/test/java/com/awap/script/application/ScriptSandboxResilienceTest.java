package com.awap.script.application;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.awap.script.domain.ScriptSandboxException;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import java.time.Duration;
import java.util.Map;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

/**
 * Interrupt points, bounded concurrency and leak metrics for the script sandbox (issue 430).
 *
 * <p>Each test owns its registry and executor so counters and permits cannot leak between tests.
 */
class ScriptSandboxResilienceTest {

  private final SimpleMeterRegistry registry = new SimpleMeterRegistry();
  private final ExecutorService pool = Executors.newCachedThreadPool();

  @AfterEach
  void shutdown() {
    pool.shutdownNow();
    registry.close();
  }

  private ScriptSandbox sandbox(long timeoutMs, long testDelayMs, int maxConcurrent) {
    return sandbox(timeoutMs, testDelayMs, 0, maxConcurrent);
  }

  private ScriptSandbox sandbox(
      long timeoutMs, long testDelayMs, long testIgnoreInterruptMs, int maxConcurrent) {
    return new ScriptSandbox(
        timeoutMs,
        256,
        Executors.newVirtualThreadPerTaskExecutor(),
        testDelayMs,
        testIgnoreInterruptMs,
        maxConcurrent,
        registry);
  }

  private double counter(String name, String outcome) {
    return registry.get(name).tag("outcome", outcome).counter().count();
  }

  private static void awaitCounter(SimpleMeterRegistry registry, String name, double expected) {
    long deadline = System.nanoTime() + Duration.ofSeconds(5).toNanos();
    while (System.nanoTime() < deadline) {
      var counter = registry.find(name).counter();
      if (counter != null && counter.count() >= expected) {
        return;
      }
      try {
        Thread.sleep(10);
      } catch (InterruptedException ex) {
        Thread.currentThread().interrupt();
        return;
      }
    }
  }

  @Test
  void recordsOneSuccessAndOneDurationSample() {
    ScriptSandbox sandbox = sandbox(1_000, 0, 4);

    assertThat(sandbox.evaluate("1 + 2 * 3", Map.of()).value()).isEqualTo(7L);

    assertThat(counter("awap.script.evaluations", "success")).isEqualTo(1.0);
    assertThat(registry.get("awap.script.duration").timer().count()).isEqualTo(1);
    assertThat(registry.find("awap.script.abandoned").counter()).isNull();
  }

  @Test
  void stopsCooperativelyWhenTheWorkerIsInterrupted() {
    Thread.currentThread().interrupt();
    try {
      assertThatThrownBy(ScriptSandbox::checkInterrupted)
          .isInstanceOf(ScriptSandboxException.class)
          .satisfies(
              ex ->
                  assertThat(((ScriptSandboxException) ex).kind())
                      .isEqualTo(ScriptSandboxException.Kind.INTERRUPTED));
    } finally {
      Thread.interrupted();
    }

    assertThatCode(ScriptSandbox::checkInterrupted).doesNotThrowAnyException();
  }

  @Test
  void refusesToStartWhenTheCallingThreadIsAlreadyInterrupted() {
    ScriptSandbox sandbox = sandbox(1_000, 0, 4);
    Thread.currentThread().interrupt();
    try {
      assertThatThrownBy(() -> sandbox.evaluate("1 + 1", Map.of()))
          .isInstanceOf(ScriptSandboxException.class)
          .satisfies(
              ex -> {
                ScriptSandboxException sandboxException = (ScriptSandboxException) ex;
                assertThat(sandboxException.isInterrupted()).isTrue();
                assertThat(sandboxException.getMessage()).contains("interrupted");
              });
    } finally {
      Thread.interrupted();
    }

    assertThat(counter("awap.script.evaluations", "interrupted")).isEqualTo(1.0);
  }

  /**
   * Issue 538: a worker that honours the interrupt stops on the timeout path. The thread is gone,
   * nothing leaks, and the critical abandoned counter must stay at zero — the timeout itself is
   * already visible through `awap.script.evaluations{outcome="timeout"}`.
   */
  @Test
  void doesNotCountATimedOutWorkerThatHonouredTheInterrupt() {
    ScriptSandbox sandbox = sandbox(50, 300, 4);

    assertThatThrownBy(() -> sandbox.evaluate("1 + 1", Map.of()))
        .isInstanceOf(ScriptSandboxException.class)
        .satisfies(ex -> assertThat(((ScriptSandboxException) ex).isTimeout()).isTrue());

    assertThat(counter("awap.script.evaluations", "timeout")).isEqualTo(1.0);
    // Give a (wrongly counted) worker time to reach its finally block before asserting absence.
    assertThatCode(() -> Thread.sleep(400)).doesNotThrowAnyException();
    assertThat(registry.find("awap.script.abandoned").counter()).isNull();
  }

  /**
   * The only thing that counts as abandoned: a worker that outlives the deadline and ignores it.
   */
  @Test
  void countsATimedOutWorkerThatIgnoresTheInterruptExactlyOnce() {
    ScriptSandbox sandbox = sandbox(50, 0, 400, 4);

    assertThatThrownBy(() -> sandbox.evaluate("1 + 1", Map.of()))
        .isInstanceOf(ScriptSandboxException.class)
        .satisfies(ex -> assertThat(((ScriptSandboxException) ex).isTimeout()).isTrue());

    awaitCounter(registry, "awap.script.abandoned", 1.0);
    // The busy worker keeps running past the assertion; a second sample must not double count.
    assertThatCode(() -> Thread.sleep(150)).doesNotThrowAnyException();

    assertThat(counter("awap.script.evaluations", "timeout")).isEqualTo(1.0);
    assertThat(registry.find("awap.script.abandoned").counter().count()).isEqualTo(1.0);
  }

  @Test
  void twoAbandonedWorkersCountTwo() {
    ScriptSandbox sandbox = sandbox(50, 0, 200, 4);

    for (int attempt = 0; attempt < 2; attempt++) {
      assertThatThrownBy(() -> sandbox.evaluate("1 + 1", Map.of()))
          .isInstanceOf(ScriptSandboxException.class)
          .satisfies(ex -> assertThat(((ScriptSandboxException) ex).isTimeout()).isTrue());
    }

    awaitCounter(registry, "awap.script.abandoned", 2.0);
    assertThat(counter("awap.script.evaluations", "timeout")).isEqualTo(2.0);
    assertThat(registry.find("awap.script.abandoned").counter().count()).isEqualTo(2.0);
  }

  @Test
  void concurrentAbandonedWorkersCountOncePerWorker() {
    ScriptSandbox sandbox = sandbox(50, 0, 300, 4);
    Future<?> first = pool.submit(() -> evaluateIgnoringFailure(sandbox));
    Future<?> second = pool.submit(() -> evaluateIgnoringFailure(sandbox));

    assertThatCode(() -> first.get(5, TimeUnit.SECONDS)).doesNotThrowAnyException();
    assertThatCode(() -> second.get(5, TimeUnit.SECONDS)).doesNotThrowAnyException();

    awaitCounter(registry, "awap.script.abandoned", 2.0);
    assertThat(registry.find("awap.script.abandoned").counter().count()).isEqualTo(2.0);
  }

  private static void evaluateIgnoringFailure(ScriptSandbox sandbox) {
    try {
      sandbox.evaluate("1 + 1", Map.of());
    } catch (ScriptSandboxException expected) {
      // The timeout is the point of the test; only the counter is asserted.
    }
  }

  @Test
  void aCallerInterruptIsNotAbandonment() throws Exception {
    ScriptSandbox sandbox = sandbox(5_000, 400, 4);
    java.util.concurrent.atomic.AtomicReference<Throwable> failure =
        new java.util.concurrent.atomic.AtomicReference<>();

    Thread caller =
        new Thread(
            () -> {
              try {
                sandbox.evaluate("1 + 1", Map.of());
              } catch (Throwable ex) {
                failure.set(ex);
              }
            });
    caller.start();
    Thread.sleep(100);
    caller.interrupt();
    caller.join(5_000);

    assertThat(failure.get()).isInstanceOf(ScriptSandboxException.class);
    assertThat(((ScriptSandboxException) failure.get()).isInterrupted()).isTrue();
    assertThatCode(() -> Thread.sleep(400)).doesNotThrowAnyException();
    // A caller interrupt is a normal cancellation, even if the worker keeps running.
    assertThat(registry.find("awap.script.abandoned").counter()).isNull();
  }

  @Test
  void aCallerInterruptIsNotAbandonmentEvenWhenTheWorkerIgnoresIt() throws Exception {
    ScriptSandbox sandbox = sandbox(5_000, 0, 600, 4);
    java.util.concurrent.atomic.AtomicReference<Throwable> failure =
        new java.util.concurrent.atomic.AtomicReference<>();

    Thread caller =
        new Thread(
            () -> {
              try {
                sandbox.evaluate("1 + 1", Map.of());
              } catch (Throwable ex) {
                failure.set(ex);
              }
            });
    caller.start();
    Thread.sleep(100);
    caller.interrupt();
    caller.join(5_000);

    assertThat(failure.get()).isInstanceOf(ScriptSandboxException.class);
    assertThat(((ScriptSandboxException) failure.get()).isInterrupted()).isTrue();
    assertThatCode(() -> Thread.sleep(700)).doesNotThrowAnyException();
    assertThat(registry.find("awap.script.abandoned").counter()).isNull();
  }

  /**
   * A worker that fails with something other than the typed sandbox exception is still reported as
   * a script failure, never as an abandoned thread. Deep nesting is the deterministic way to push
   * the recursive-descent parser into a stack overflow inside the worker.
   */
  @Test
  void anUnexpectedWorkerFailureIsReportedAsAScriptFailure() {
    ScriptSandbox sandbox = sandbox(5_000, 0, 4);
    String nested = "(".repeat(1_900) + "1" + ")".repeat(1_900);
    assertThat(nested.length()).isLessThanOrEqualTo(ScriptSandbox.MAX_SCRIPT_CHARS);

    assertThatThrownBy(() -> sandbox.evaluate(nested, Map.of()))
        .isInstanceOf(ScriptSandboxException.class)
        .satisfies(ex -> assertThat(ex.getMessage()).startsWith("Script failed:"));

    assertThat(registry.find("awap.script.abandoned").counter()).isNull();
  }

  @Test
  void anInterruptBeforeStartIsNotAbandonment() {
    ScriptSandbox sandbox = sandbox(50, 0, 200, 4);
    Thread.currentThread().interrupt();
    try {
      assertThatThrownBy(() -> sandbox.evaluate("1 + 1", Map.of()))
          .isInstanceOf(ScriptSandboxException.class)
          .satisfies(ex -> assertThat(((ScriptSandboxException) ex).isInterrupted()).isTrue());
    } finally {
      Thread.interrupted();
    }

    assertThat(registry.find("awap.script.abandoned").counter()).isNull();
  }

  @Test
  void executorRejectionIsNotAbandonment() {
    ExecutorService rejecting = Executors.newSingleThreadExecutor();
    rejecting.shutdown();
    ScriptSandbox sandbox = new ScriptSandbox(500, 256, rejecting, 0, 0, 4, registry);

    assertThatThrownBy(() -> sandbox.evaluate("1 + 1", Map.of()))
        .isInstanceOf(java.util.concurrent.RejectedExecutionException.class);

    assertThat(registry.find("awap.script.abandoned").counter()).isNull();
  }

  @Test
  void interruptingTheCallingThreadStopsTheWaitCooperatively() throws Exception {
    ScriptSandbox sandbox = sandbox(5_000, 1_000, 4);
    java.util.concurrent.atomic.AtomicReference<Throwable> failure =
        new java.util.concurrent.atomic.AtomicReference<>();

    Thread caller =
        new Thread(
            () -> {
              try {
                sandbox.evaluate("1 + 1", Map.of());
              } catch (Throwable ex) {
                failure.set(ex);
              }
            });
    caller.start();
    Thread.sleep(100);
    caller.interrupt();
    caller.join(5_000);

    assertThat(failure.get()).isInstanceOf(ScriptSandboxException.class);
    assertThat(((ScriptSandboxException) failure.get()).isInterrupted()).isTrue();
    assertThat(counter("awap.script.evaluations", "interrupted")).isEqualTo(1.0);
  }

  @Test
  void boundsConcurrencyAndReleasesThePermitAfterwards() throws Exception {
    ScriptSandbox sandbox = sandbox(2_000, 200, 1);

    Future<?> first = pool.submit(() -> sandbox.evaluate("1 + 1", Map.of()));
    Thread.sleep(50);

    assertThatThrownBy(() -> sandbox.evaluate("2 + 2", Map.of()))
        .isInstanceOf(ScriptSandboxException.class)
        .satisfies(ex -> assertThat(((ScriptSandboxException) ex).isRejected()).isTrue());

    first.get(5, TimeUnit.SECONDS);

    // The permit is released in a finally block, so the next call is admitted again.
    assertThat(sandbox.evaluate("3 + 3", Map.of()).value()).isEqualTo(6L);
    assertThat(counter("awap.script.evaluations", "rejected")).isEqualTo(1.0);
    assertThat(counter("awap.script.evaluations", "success")).isEqualTo(2.0);
  }
}
