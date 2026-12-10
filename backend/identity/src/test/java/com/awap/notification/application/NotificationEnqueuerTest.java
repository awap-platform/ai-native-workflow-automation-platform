package com.awap.notification.application;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import com.awap.common.api.AwapException;
import com.awap.notification.domain.NotificationChannel;
import com.awap.notification.domain.NotificationDedupeKeyFactory;
import com.awap.notification.domain.NotificationDelivery;
import com.awap.notification.infrastructure.NotificationDeliveryRepository;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.dao.DataIntegrityViolationException;

/** The transactional enqueue path: a durable row now, the provider call after the commit. */
class NotificationEnqueuerTest {

  private static final Instant NOW = Instant.parse("2026-07-01T08:00:00Z");
  private static final UUID TENANT = UUID.randomUUID();

  private final NotificationTemplateRenderer renderer = mock(NotificationTemplateRenderer.class);
  private final Map<String, NotificationDelivery> persisted = new ConcurrentHashMap<>();
  private final AtomicReference<NotificationDelivery> lastSaved = new AtomicReference<>();
  private final CountingAdapter adapter = new CountingAdapter();
  private final SimpleMeterRegistry meterRegistry = new SimpleMeterRegistry();
  private NotificationDeliveryRepository repository;
  private NotificationEnqueuer enqueuer;

  @BeforeEach
  void setUp() {
    repository = mock(NotificationDeliveryRepository.class);
    when(repository.save(any()))
        .thenAnswer(
            invocation -> {
              NotificationDelivery delivery = invocation.getArgument(0);
              lastSaved.set(delivery);
              persisted.put(key(delivery.getTenantId(), delivery.getDedupeKey()), delivery);
              return delivery;
            });
    when(repository.findByTenantIdAndDedupeKey(any(), any()))
        .thenAnswer(
            invocation ->
                Optional.ofNullable(
                    persisted.get(key(invocation.getArgument(0), invocation.getArgument(1)))));
    enqueuer =
        new NotificationEnqueuer(
            List.of(adapter),
            repository,
            new NotificationDedupeKeyFactory(),
            new NotificationDedupeWindowResolver(new NotificationDedupeProperties(), renderer),
            meterRegistry,
            Clock.fixed(NOW, ZoneOffset.UTC));
  }

  @Test
  void writesAPendingRowDueNowWithoutCallingTheChannel() {
    boolean created =
        enqueuer.enqueue(
            TENANT,
            "admin@acme.com",
            NotificationChannel.EMAIL,
            "tenant-signup-verification",
            "en",
            "{\"tenantName\":\"Acme\"}",
            "signup-1",
            "token-1",
            NotificationService.DEFAULT_EVENT_TYPE);

    assertThat(created).isTrue();
    NotificationDelivery delivery = lastSaved.get();
    assertThat(delivery.getStatus()).isEqualTo("PENDING");
    assertThat(delivery.getNextAttemptAt()).isEqualTo(NOW);
    assertThat(delivery.getChannel()).isEqualTo(NotificationChannel.EMAIL);
    // The provider call belongs to the scheduler, which runs after the signup transaction commits.
    assertThat(adapter.invocations).isZero();
    assertThat(enqueued("tenant-signup-verification")).isEqualTo(1.0);
  }

  @Test
  void isSuppressedWhileTheDedupeWindowIsActive() {
    assertThat(
            enqueuer.enqueue(
                TENANT,
                "admin@acme.com",
                NotificationChannel.EMAIL,
                "welcome",
                "en",
                null,
                "signup-1",
                "token-1",
                NotificationService.DEFAULT_EVENT_TYPE))
        .isTrue();

    boolean second =
        enqueuer.enqueue(
            TENANT,
            "admin@acme.com",
            NotificationChannel.EMAIL,
            "welcome",
            "en",
            null,
            "signup-1",
            "token-1",
            NotificationService.DEFAULT_EVENT_TYPE);

    assertThat(second).isFalse();
    assertThat(
            meterRegistry
                .counter(
                    NotificationService.SUPPRESSED_METRIC,
                    "policy",
                    "TRANSACTIONAL",
                    "template",
                    "welcome",
                    "reason",
                    "existing")
                .count())
        .isEqualTo(1.0);
    assertThat(enqueued("welcome")).isEqualTo(1.0);
  }

  @Test
  void rejectsAChannelThatHasNoAdapter() {
    NotificationEnqueuer withoutAdapters =
        new NotificationEnqueuer(
            List.of(),
            repository,
            new NotificationDedupeKeyFactory(),
            new NotificationDedupeWindowResolver(new NotificationDedupeProperties(), renderer),
            meterRegistry,
            Clock.fixed(NOW, ZoneOffset.UTC));

    assertThatThrownBy(
            () ->
                withoutAdapters.enqueue(
                    TENANT,
                    "admin@acme.com",
                    NotificationChannel.EMAIL,
                    "welcome",
                    "en",
                    null,
                    null,
                    null,
                    null))
        .isInstanceOf(AwapException.class)
        .hasMessageContaining("No adapter configured");
  }

  @Test
  void losesTheConcurrentInsertRaceWithoutSending() {
    NotificationDeliveryRepository racing = mock(NotificationDeliveryRepository.class);
    doThrow(new DataIntegrityViolationException("duplicate")).when(racing).save(any());
    NotificationEnqueuer racingEnqueuer =
        new NotificationEnqueuer(
            List.of(adapter),
            racing,
            new NotificationDedupeKeyFactory(),
            new NotificationDedupeWindowResolver(new NotificationDedupeProperties(), renderer),
            meterRegistry,
            Clock.fixed(NOW, ZoneOffset.UTC));

    boolean created =
        racingEnqueuer.enqueue(
            TENANT,
            "admin@acme.com",
            NotificationChannel.EMAIL,
            "welcome",
            "en",
            null,
            "signup-1",
            "token-1",
            NotificationService.DEFAULT_EVENT_TYPE);

    assertThat(created).isFalse();
    assertThat(adapter.invocations).isZero();
    assertThat(
            meterRegistry
                .counter(
                    NotificationService.SUPPRESSED_METRIC,
                    "policy",
                    "TRANSACTIONAL",
                    "template",
                    "welcome",
                    "reason",
                    "constraint")
                .count())
        .isEqualTo(1.0);
  }

  private double enqueued(String template) {
    return meterRegistry
        .counter(NotificationEnqueuer.ENQUEUED_METRIC, "template", template)
        .count();
  }

  private static String key(UUID tenantId, String dedupeKey) {
    return tenantId + ":" + dedupeKey;
  }

  /** Adapter that records dispatches; the enqueue path must never reach it. */
  private static final class CountingAdapter implements NotificationChannelAdapter {
    private int invocations;

    @Override
    public NotificationChannel channel() {
      return NotificationChannel.EMAIL;
    }

    @Override
    public String dispatch(NotificationMessage message) {
      invocations++;
      return null;
    }
  }
}
