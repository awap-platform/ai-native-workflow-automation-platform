package com.awap.script.application;

import com.awap.script.domain.ScriptSandboxException;
import io.micrometer.core.instrument.MeterRegistry;
import java.util.concurrent.Callable;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;

/**
 * Runs one unit of sandboxed work with a hard timeout and counts genuinely abandoned workers.
 *
 * <p><b>Abandoned</b> means a worker that outlived the deadline <em>and</em> never observed the
 * interrupt: the thread is still running, so it is a real thread/CPU leak. A worker that stops
 * through the interrupt path is an ordinary timeout — the thread is gone — and is left to {@code
 * awap.script.evaluations{outcome="timeout"}} (issue 538). Counting every timeout made the critical
 * {@code AwapScriptAbandoned} alert fire on expected behaviour and hid real leaks.
 *
 * <p>Extracted from {@link ScriptSandbox} so the sandbox keeps the grammar, the limits and the
 * concurrency guard while the cancellation accounting lives in one place.
 */
final class ScriptSandboxRunner {

  private final ExecutorService executor;
  private final long timeoutMs;
  private final long testDelayMs;
  private final long testIgnoreInterruptMs;
  private final MeterRegistry meterRegistry;

  /**
   * @param testDelayMs test-only: the worker sleeps this long before evaluating, so a timeout can
   *     be forced without a slow script
   * @param testIgnoreInterruptMs test-only: the worker busy-loops this long and swallows
   *     interrupts, which is how a non-cooperative script is simulated deterministically
   */
  ScriptSandboxRunner(
      ExecutorService executor,
      long timeoutMs,
      long testDelayMs,
      long testIgnoreInterruptMs,
      MeterRegistry meterRegistry) {
    this.executor = executor;
    this.timeoutMs = Math.max(1, timeoutMs);
    this.testDelayMs = Math.max(0, testDelayMs);
    this.testIgnoreInterruptMs = Math.max(0, testIgnoreInterruptMs);
    this.meterRegistry = meterRegistry;
  }

  /** Runs {@code work} on the executor, bounded by the timeout, and maps every failure. */
  <T> T call(Callable<T> work) {
    // Why the caller stopped waiting, if it did. A caller interrupt is not abandonment: the worker
    // is expected to stop, and nothing leaks unless it refuses to.
    AtomicReference<AbortReason> abortReason = new AtomicReference<>();
    // Set by the worker only when it actually exits through the interrupt path.
    AtomicBoolean interruptObserved = new AtomicBoolean();
    Future<T> future =
        executor.submit(
            () -> {
              try {
                awaitStartupSeams();
                return work.call();
              } catch (InterruptedException ex) {
                // A cooperative worker: it observed the interrupt and left. Not a leak.
                interruptObserved.set(true);
                Thread.currentThread().interrupt();
                throw new ScriptSandboxException(
                    "Script execution was interrupted.", ScriptSandboxException.Kind.INTERRUPTED);
              } catch (RuntimeException ex) {
                // A typed INTERRUPTED exit from the parser means the worker did cooperate.
                boolean interruptedExit =
                    ex instanceof ScriptSandboxException sandbox && sandbox.isInterrupted();
                interruptObserved.compareAndSet(false, interruptedExit);
                throw ex;
              } finally {
                recordWorkerExit(abortReason.get(), interruptObserved.get());
              }
            });
    try {
      return future.get(timeoutMs, TimeUnit.MILLISECONDS);
    } catch (TimeoutException ex) {
      abortReason.compareAndSet(null, AbortReason.TIMEOUT);
      future.cancel(true);
      throw timeoutException();
    } catch (InterruptedException ex) {
      abortReason.compareAndSet(null, AbortReason.CALLER_INTERRUPT);
      future.cancel(true);
      Thread.currentThread().interrupt();
      throw new ScriptSandboxException(
          "Script execution was interrupted.", ScriptSandboxException.Kind.INTERRUPTED);
    } catch (ExecutionException ex) {
      if (ex.getCause() instanceof ScriptSandboxException sandbox) {
        throw sandbox;
      }
      throw new ScriptSandboxException("Script failed: " + ex.getCause().getMessage());
    }
  }

  ScriptSandboxException timeoutException() {
    return new ScriptSandboxException(
        "Script timed out after " + timeoutMs + "ms.", ScriptSandboxException.Kind.TIMEOUT);
  }

  /** Test seams: a delayed start and an interrupt-swallowing busy loop. */
  private void awaitStartupSeams() throws InterruptedException {
    if (testDelayMs > 0) {
      Thread.sleep(testDelayMs);
    }
    if (testIgnoreInterruptMs > 0) {
      ignoreInterruptsFor(testIgnoreInterruptMs);
    }
  }

  /**
   * Counts a worker as abandoned only when it outlived the deadline and never observed the
   * interrupt (issue 538).
   */
  private void recordWorkerExit(AbortReason reason, boolean interruptObserved) {
    if (reason == AbortReason.TIMEOUT && !interruptObserved) {
      meterRegistry.counter("awap.script.abandoned").increment();
    }
  }

  /**
   * Busy-loops for {@code millis} while swallowing interrupts, so a test can prove that a worker
   * which ignores cancellation is the only thing the abandoned counter reports.
   */
  private static void ignoreInterruptsFor(long millis) {
    long deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(millis);
    while (System.nanoTime() < deadline) {
      Thread.interrupted();
    }
  }

  /** Why the caller stopped waiting for the worker. */
  private enum AbortReason {
    TIMEOUT,
    CALLER_INTERRUPT
  }
}
