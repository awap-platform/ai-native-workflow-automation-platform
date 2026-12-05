package com.awap.common.resilience;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.time.Duration;
import java.time.Instant;
import java.util.List;
import org.junit.jupiter.api.Test;

class RetryStateTest {

  private static final Instant NOW = Instant.parse("2026-12-05T10:00:00Z");
  private static final RetryPolicy POLICY =
      RetryPolicy.exact(3, List.of(Duration.ofSeconds(1), Duration.ofSeconds(5)));

  @Test
  void initialStateIsDueImmediately() {
    RetryState state = RetryState.initial(NOW);

    assertThat(state.attempt()).isZero();
    assertThat(state.nextAttemptAt()).isEqualTo(NOW);
    assertThat(state.isDue(NOW)).isTrue();
    assertThat(state.hasAttemptsLeft(POLICY)).isTrue();
  }

  @Test
  void afterFailureIncrementsTheAttemptAndSchedulesTheNextInstant() {
    RetryState state = RetryState.initial(NOW).afterFailure(POLICY, NOW, 0.0d);

    assertThat(state.attempt()).isEqualTo(1);
    assertThat(state.nextAttemptAt()).isEqualTo(NOW.plusSeconds(1));
    assertThat(state.isDue(NOW)).isFalse();
    assertThat(state.isDue(NOW.plusSeconds(1))).isTrue();
  }

  @Test
  void consecutiveFailuresWalkTheDelaySequence() {
    RetryState state = RetryState.initial(NOW);
    Instant first = NOW.plusSeconds(1);
    state = state.afterFailure(POLICY, NOW, 0.0d);
    state = state.afterFailure(POLICY, first, 0.0d);

    assertThat(state.attempt()).isEqualTo(2);
    assertThat(state.nextAttemptAt()).isEqualTo(first.plusSeconds(5));
  }

  @Test
  void theBudgetEndsAtMaxAttempts() {
    RetryState state = RetryState.initial(NOW);
    Instant cursor = NOW;
    for (int index = 0; index < 3; index++) {
      state = state.afterFailure(POLICY, cursor, 0.0d);
      cursor = state.nextAttemptAt();
    }

    assertThat(state.attempt()).isEqualTo(3);
    assertThat(state.hasAttemptsLeft(POLICY)).isFalse();
  }

  @Test
  void afterFailureAppliesTheJitterRoll() {
    RetryPolicy jittered = RetryPolicy.of(3, List.of(Duration.ofSeconds(10)), 0.5d, Duration.ZERO);

    RetryState state = RetryState.initial(NOW).afterFailure(jittered, NOW, -0.5d);

    assertThat(state.nextAttemptAt()).isEqualTo(NOW.plusMillis(7_500));
  }

  @Test
  void rejectsInvalidState() {
    assertThatThrownBy(() -> new RetryState(-1, NOW))
        .isInstanceOf(IllegalArgumentException.class)
        .hasMessageContaining("attempt");
    assertThatThrownBy(() -> new RetryState(0, null)).isInstanceOf(NullPointerException.class);
    assertThatThrownBy(() -> RetryState.initial(null)).isInstanceOf(NullPointerException.class);
    assertThatThrownBy(() -> RetryState.initial(NOW).afterFailure(null, NOW, 0.0d))
        .isInstanceOf(NullPointerException.class);
    assertThatThrownBy(() -> RetryState.initial(NOW).isDue(null))
        .isInstanceOf(NullPointerException.class);
  }
}
