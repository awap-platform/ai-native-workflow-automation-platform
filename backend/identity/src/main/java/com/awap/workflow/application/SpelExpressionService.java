package com.awap.workflow.application;

import com.awap.common.api.AwapException;
import com.awap.common.api.ErrorCode;
import com.github.benmanes.caffeine.cache.Cache;
import com.github.benmanes.caffeine.cache.Caffeine;
import io.micrometer.core.instrument.Gauge;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Collection;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Future;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.regex.Pattern;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.expression.EvaluationContext;
import org.springframework.expression.Expression;
import org.springframework.expression.MethodResolver;
import org.springframework.expression.ParseException;
import org.springframework.expression.spel.standard.SpelExpressionParser;
import org.springframework.expression.spel.support.ReflectiveMethodResolver;
import org.springframework.expression.spel.support.SimpleEvaluationContext;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;

/** Validates and evaluates SpEL expressions inside a restricted, read-only, time-boxed sandbox. */
@Service
public class SpelExpressionService {

  /** Upper bound shared with the designer so a pathological expression cannot freeze the UI. */
  public static final int MAX_EXPRESSION_LENGTH = 2000;

  /** Maximum parenthesis/bracket nesting accepted before parsing. */
  public static final int MAX_NESTING_DEPTH = 40;

  /** Maximum identifier/token count accepted before parsing. */
  public static final int MAX_IDENTIFIERS = 200;

  private static final long EVALUATION_TIMEOUT_MILLIS = 100;
  private static final int EXECUTOR_THREADS = 8;
  private static final int EXECUTOR_QUEUE = 64;
  private static final int CACHE_MAX_ENTRIES = 2048;
  private static final Duration CACHE_TTL = Duration.ofMinutes(10);

  private static final List<String> FORBIDDEN_PATTERNS =
      List.of(
          "T(",
          "new ",
          ".class",
          "getClass",
          "System",
          "Runtime",
          "ProcessBuilder",
          "ClassLoader",
          "exec",
          "reflect");

  private static final Set<String> WHITELISTED_FUNCTIONS =
      Set.of(
          "hasRole",
          "hasAnyRole",
          "matches",
          "length",
          "isEmpty",
          "size",
          "upper",
          "lower",
          "coalesce",
          "abs");

  private static final Pattern IDENTIFIER = Pattern.compile("[A-Za-z_#][A-Za-z0-9_#]*");

  private static final AtomicInteger ACTIVE_THREADS = new AtomicInteger();
  private static final AtomicLong ABANDONED_THREADS = new AtomicLong();
  private static final AtomicInteger EXECUTOR_SEQUENCE = new AtomicInteger();

  private static final ThreadPoolExecutor EXECUTOR =
      new ThreadPoolExecutor(
          EXECUTOR_THREADS,
          EXECUTOR_THREADS,
          60,
          TimeUnit.SECONDS,
          new ArrayBlockingQueue<>(EXECUTOR_QUEUE),
          runnable -> {
            Thread thread = new Thread(runnable, "spel-" + EXECUTOR_SEQUENCE.incrementAndGet());
            thread.setDaemon(true);
            return thread;
          },
          new ThreadPoolExecutor.AbortPolicy());

  private static final MethodResolver WHITELISTED_METHOD_RESOLVER =
      (context, target, name, argumentTypes) -> {
        if (target instanceof SpelFunctions && WHITELISTED_FUNCTIONS.contains(name)) {
          return new ReflectiveMethodResolver().resolve(context, target, name, argumentTypes);
        }
        return null;
      };

  private final SpelExpressionParser parser = new SpelExpressionParser();
  private final Cache<String, Expression> expressionCache =
      Caffeine.newBuilder().maximumSize(CACHE_MAX_ENTRIES).expireAfterWrite(CACHE_TTL).build();
  private final MeterRegistry meterRegistry;
  private final AtomicInteger parseCount = new AtomicInteger();

  public SpelExpressionService() {
    this(new SimpleMeterRegistry());
  }

  @Autowired
  public SpelExpressionService(MeterRegistry meterRegistry) {
    this.meterRegistry = meterRegistry;
    Gauge.builder("awap_expression_active_threads", ACTIVE_THREADS, AtomicInteger::get)
        .description("SpEL evaluation tasks currently running")
        .register(meterRegistry);
    Gauge.builder("awap_expression_abandoned_threads", ABANDONED_THREADS, AtomicLong::get)
        .description("Timed-out SpEL tasks that eventually finished after the caller gave up")
        .register(meterRegistry);
  }

  /**
   * Collects every reason the expression cannot be persisted.
   *
   * <p>A blank expression is a valid, unconditional transition and therefore yields no problems.
   * The length guard runs before the denylist and parsing so an oversized payload is rejected with
   * a single, clear message instead of a parser-specific failure.
   */
  public List<String> problems(String expression) {
    if (expression == null || expression.isBlank()) {
      return new ArrayList<>();
    }
    return validateAndParse(expression).problems();
  }

  public void validate(String expression) {
    List<String> problems = problems(expression);
    if (!problems.isEmpty()) {
      throw new AwapException(
          ErrorCode.VALIDATION_FAILED, HttpStatus.BAD_REQUEST, problems.getFirst());
    }
  }

  public Object evaluate(String expression, Object root) {
    if (expression == null || expression.isBlank()) {
      return Boolean.TRUE;
    }
    assertNotInterrupted();
    Expression parsed = assertSafeAndParse(expression);
    EvaluationContext context =
        SimpleEvaluationContext.forReadOnlyDataBinding()
            .withMethodResolvers(WHITELISTED_METHOD_RESOLVER)
            .withRootObject(root)
            .build();
    registerWhitelistedFunctions(context);
    return evaluateWithTimeout(parsed, context);
  }

  /** Evaluates an expression with named variables (e.g. {@code #amount > 100}) in the sandbox. */
  public Object evaluate(String expression, Map<String, Object> variables) {
    if (expression == null || expression.isBlank()) {
      return Boolean.TRUE;
    }
    assertNotInterrupted();
    Expression parsed = assertSafeAndParse(expression);
    assertPrimitiveVariables(variables);
    EvaluationContext context =
        SimpleEvaluationContext.forReadOnlyDataBinding()
            .withMethodResolvers(WHITELISTED_METHOD_RESOLVER)
            .build();
    variables.forEach(context::setVariable);
    registerWhitelistedFunctions(context);
    return evaluateWithTimeout(parsed, context);
  }

  /** Runs the same validation used by publish-time validation, on every evaluation. */
  private Expression assertSafeAndParse(String expression) {
    Expression cached = expressionCache.getIfPresent(expression);
    if (cached != null) {
      return cached;
    }
    ValidationResult result = validateAndParse(expression);
    if (!result.problems().isEmpty()) {
      meterRegistry
          .counter("awap_expression_rejected_total", "reason", "legacy_invalid")
          .increment();
      throw new AwapException(
          ErrorCode.VALIDATION_FAILED, HttpStatus.BAD_REQUEST, result.problems().getFirst());
    }
    expressionCache.put(expression, result.expression());
    return result.expression();
  }

  private ValidationResult validateAndParse(String expression) {
    List<String> problems = new ArrayList<>();
    if (expression.length() > MAX_EXPRESSION_LENGTH) {
      problems.add(
          "Expression exceeds the maximum length of " + MAX_EXPRESSION_LENGTH + " characters.");
      return new ValidationResult(problems, null);
    }
    for (String pattern : FORBIDDEN_PATTERNS) {
      if (expression.contains(pattern)) {
        problems.add("Expression contains a forbidden pattern: " + pattern);
      }
    }
    if (nestingDepth(expression) > MAX_NESTING_DEPTH) {
      problems.add("Expression exceeds the maximum nesting depth of " + MAX_NESTING_DEPTH + ".");
    }
    if (IDENTIFIER.matcher(expression).results().count() > MAX_IDENTIFIERS) {
      problems.add("Expression exceeds the maximum identifier count of " + MAX_IDENTIFIERS + ".");
    }
    if (!problems.isEmpty()) {
      return new ValidationResult(problems, null);
    }
    try {
      Expression parsed = parser.parseExpression(expression);
      parseCount.incrementAndGet();
      return new ValidationResult(problems, parsed);
    } catch (ParseException ex) {
      problems.add("Expression is invalid.");
      return new ValidationResult(problems, null);
    }
  }

  private static int nestingDepth(String expression) {
    int depth = 0;
    int max = 0;
    for (int index = 0; index < expression.length(); index++) {
      char character = expression.charAt(index);
      if (character == '(' || character == '[' || character == '{') {
        depth++;
        max = Math.max(max, depth);
      } else if (character == ')' || character == ']' || character == '}') {
        depth = Math.max(0, depth - 1);
      }
    }
    return max;
  }

  private void assertPrimitiveVariables(Map<String, Object> variables) {
    for (Map.Entry<String, Object> entry : variables.entrySet()) {
      if (!isPrimitiveValue(entry.getValue())) {
        meterRegistry
            .counter("awap_expression_rejected_total", "reason", "non_primitive")
            .increment();
        throw new AwapException(
            ErrorCode.VALIDATION_FAILED,
            HttpStatus.BAD_REQUEST,
            "Expression variable '" + entry.getKey() + "' must be a JSON primitive.");
      }
    }
  }

  private static boolean isPrimitiveValue(Object value) {
    if (value == null
        || value instanceof String
        || value instanceof Number
        || value instanceof Boolean
        || value instanceof Character
        || value instanceof Enum<?>) {
      return true;
    }
    if (value instanceof Map<?, ?> map) {
      return map.values().stream().allMatch(SpelExpressionService::isPrimitiveValue);
    }
    if (value instanceof Collection<?> collection) {
      return collection.stream().allMatch(SpelExpressionService::isPrimitiveValue);
    }
    return false;
  }

  /** Exposes the whitelisted functions as {@code #fn.<name>(...)} inside the sandbox. */
  private void registerWhitelistedFunctions(EvaluationContext context) {
    context.setVariable("fn", new SpelFunctions());
  }

  Object evaluateWithTimeout(Expression expression, EvaluationContext context) {
    return evaluateWithTimeout(expression, context, EXECUTOR);
  }

  Object evaluateWithTimeout(
      Expression expression, EvaluationContext context, ThreadPoolExecutor executor) {
    assertNotInterrupted();
    AtomicInteger abandonedFlag = new AtomicInteger();
    Future<Object> future;
    try {
      future =
          executor.submit(
              () -> {
                ACTIVE_THREADS.incrementAndGet();
                try {
                  return expression.getValue(context);
                } finally {
                  ACTIVE_THREADS.decrementAndGet();
                  if (abandonedFlag.get() == 1) {
                    ABANDONED_THREADS.incrementAndGet();
                  }
                }
              });
    } catch (RejectedExecutionException ex) {
      meterRegistry.counter("awap_expression_rejected_total", "reason", "busy").increment();
      throw new AwapException(
          ErrorCode.VALIDATION_FAILED,
          HttpStatus.TOO_MANY_REQUESTS,
          "EXPRESSION_BUSY: evaluation capacity is exhausted; retry shortly.");
    }
    try {
      return future.get(EVALUATION_TIMEOUT_MILLIS, TimeUnit.MILLISECONDS);
    } catch (TimeoutException ex) {
      abandonedFlag.set(1);
      future.cancel(true);
      meterRegistry.counter("awap_expression_rejected_total", "reason", "timeout").increment();
      throw new AwapException(
          ErrorCode.VALIDATION_FAILED,
          HttpStatus.REQUEST_TIMEOUT,
          "Expression evaluation timed out.");
    } catch (InterruptedException ex) {
      // The caller gave up on the result but the worker is still evaluating: cancel it and count
      // it as abandoned, otherwise the gauge hides a thread that keeps burning a pool slot.
      // The interrupt is restored so the caller's shutdown or cancellation is not swallowed.
      abandonedFlag.set(1);
      future.cancel(true);
      Thread.currentThread().interrupt();
      throw interruptedEvaluation();
    } catch (ExecutionException ex) {
      // Keep the evaluator's own failure attached: the message stays stable for clients while the
      // cause survives for the logs and for anyone debugging a rejected expression.
      throw new AwapException(
          ErrorCode.VALIDATION_FAILED,
          HttpStatus.BAD_REQUEST,
          "Expression evaluation failed.",
          ex.getCause());
    }
  }

  /**
   * Fails fast when the calling thread is already interrupted, without clearing the flag.
   *
   * <p>A request thread can arrive here already interrupted (shutdown, cancellation, a previous
   * timeout). Dispatching an evaluation for a caller that will never read the result only burns a
   * pool slot, so the call is mapped to the same error the blocking path produces.
   */
  private static void assertNotInterrupted() {
    if (Thread.currentThread().isInterrupted()) {
      throw interruptedEvaluation();
    }
  }

  /** Single definition of the interrupted mapping so both exit points stay identical. */
  private static AwapException interruptedEvaluation() {
    return new AwapException(
        ErrorCode.VALIDATION_FAILED,
        HttpStatus.INTERNAL_SERVER_ERROR,
        "Expression evaluation interrupted.");
  }

  int parseCount() {
    return parseCount.get();
  }

  int cachedExpressionCount() {
    return (int) expressionCache.estimatedSize();
  }

  static int activeThreads() {
    return ACTIVE_THREADS.get();
  }

  static long abandonedThreads() {
    return ABANDONED_THREADS.get();
  }

  static int executorThreads() {
    return EXECUTOR.getMaximumPoolSize();
  }

  static int executorQueueCapacity() {
    return EXECUTOR_QUEUE;
  }

  private record ValidationResult(List<String> problems, Expression expression) {}
}
