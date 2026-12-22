package com.awap.analytics.application;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.awap.analytics.domain.SlaMonthlyReport;
import com.awap.analytics.infrastructure.SlaMonthlyReportRepository;
import com.awap.analytics.infrastructure.SlaMonthlyReportRepository.ProcessBreachCount;
import com.awap.analytics.infrastructure.SlaMonthlyReportRepository.SourceCount;
import com.awap.common.api.AwapException;
import com.awap.common.api.ErrorCode;
import com.awap.engine.application.OutboxEventPublisher;
import com.awap.identity.domain.Role;
import com.awap.identity.domain.User;
import com.awap.identity.infrastructure.UserRepository;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import java.io.ByteArrayOutputStream;
import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.Instant;
import java.time.YearMonth;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.http.HttpStatus;

/** Monthly SLA report aggregation, idempotency, rendering and notification branches (issue 629). */
class SlaMonthlyReportServiceTest {

  private static final UUID TENANT = UUID.randomUUID();
  private static final Instant NOW = Instant.parse("2026-07-01T01:15:00Z");
  private static final YearMonth JUNE = YearMonth.of(2026, 6);

  private final SlaMonthlyReportRepository repository = mock(SlaMonthlyReportRepository.class);
  private final UserRepository users = mock(UserRepository.class);
  private final OutboxEventPublisher outbox = mock(OutboxEventPublisher.class);
  private final SimpleMeterRegistry registry = new SimpleMeterRegistry();
  private final Clock clock = Clock.fixed(NOW, ZoneOffset.UTC);

  @BeforeEach
  void defaults() {
    when(repository.findByTenantAndMonth(any(), any())).thenReturn(Optional.empty());
    when(repository.insertIfAbsent(any())).thenReturn(true);
    when(repository.findActiveTenantIds()).thenReturn(List.of(TENANT));
  }

  private SlaMonthlyReportService service(boolean notifyEnabled) {
    return new SlaMonthlyReportService(
        repository, users, outbox, registry, new ObjectMapper(), notifyEnabled, 24, clock);
  }

  private SlaMonthlyReportService service(boolean notifyEnabled, ObjectMapper mapper) {
    return new SlaMonthlyReportService(
        repository, users, outbox, registry, mapper, notifyEnabled, 24, clock);
  }

  private static User admin(String email) {
    User user = mock(User.class);
    when(user.getEmail()).thenReturn(email);
    return user;
  }

  @Test
  void aggregatesDeadlinesWarningsBreachesAndBreachRate() {
    UUID definition = UUID.randomUUID();
    when(repository.countTaskDeadlinesBySource(
            TENANT, Instant.parse("2026-06-01T00:00:00Z"), Instant.parse("2026-07-01T00:00:00Z")))
        .thenReturn(List.of(new SourceCount("TASK", 3), new SourceCount("APPROVAL", 1)));
    when(repository.countProcessDeadlines(
            TENANT, Instant.parse("2026-06-01T00:00:00Z"), Instant.parse("2026-07-01T00:00:00Z")))
        .thenReturn(2L);
    when(repository.countWarningsBySource(
            TENANT, Instant.parse("2026-06-01T00:00:00Z"), Instant.parse("2026-07-01T00:00:00Z")))
        .thenReturn(List.of(new SourceCount("TASK", 2), new SourceCount("PROCESS", 1)));
    when(repository.countBreachesBySource(
            TENANT, Instant.parse("2026-06-01T00:00:00Z"), Instant.parse("2026-07-01T00:00:00Z")))
        .thenReturn(List.of(new SourceCount("TASK", 1), new SourceCount("APPROVAL", 1)));
    when(repository.topBreachingProcesses(
            TENANT,
            Instant.parse("2026-06-01T00:00:00Z"),
            Instant.parse("2026-07-01T00:00:00Z"),
            5))
        .thenReturn(List.of(new ProcessBreachCount(definition, 4)));

    SlaMonthlyReport report = service(false).generateForTenant(TENANT, JUNE);

    assertThat(report.tenantId()).isEqualTo(TENANT);
    assertThat(report.month()).isEqualTo("2026-06");
    assertThat(report.periodStart()).isEqualTo(Instant.parse("2026-06-01T00:00:00Z"));
    assertThat(report.periodEnd()).isEqualTo(Instant.parse("2026-07-01T00:00:00Z"));
    assertThat(report.totals()).isEqualTo(new SlaMonthlyReport.Totals(6, 3, 2));
    assertThat(report.breachRate()).isEqualTo(2.0 / 6.0);
    assertThat(report.bySource())
        .containsExactly(
            new SlaMonthlyReport.SourceBreakdown("APPROVAL", 1, 0, 1),
            new SlaMonthlyReport.SourceBreakdown("PROCESS", 2, 1, 0),
            new SlaMonthlyReport.SourceBreakdown("TASK", 3, 2, 1));
    assertThat(report.topProcesses())
        .containsExactly(new SlaMonthlyReport.TopProcess(definition, 4));
    assertThat(
            registry.get(SlaMonthlyReportService.REPORTS_METRIC).tag("result", "success").counter())
        .isNotNull();
    assertThat(registry.get(SlaMonthlyReportService.DURATION_METRIC).timer().count()).isEqualTo(1);
  }

  @Test
  void generatesAValidZeroReportForAnEmptyMonth() {
    when(repository.countTaskDeadlinesBySource(any(), any(), any())).thenReturn(List.of());
    when(repository.countWarningsBySource(any(), any(), any())).thenReturn(List.of());
    when(repository.countBreachesBySource(any(), any(), any())).thenReturn(List.of());
    when(repository.topBreachingProcesses(any(), any(), any(), anyInt())).thenReturn(List.of());

    SlaMonthlyReport report = service(false).generateForTenant(TENANT, JUNE);

    assertThat(report.totals()).isEqualTo(new SlaMonthlyReport.Totals(0, 0, 0));
    assertThat(report.breachRate()).isZero();
    assertThat(report.bySource()).isEmpty();
    assertThat(report.topProcesses()).isEmpty();
  }

  @Test
  void usesTheUtcHalfOpenMonthBoundariesForEveryAggregation() {
    Instant start = Instant.parse("2026-06-01T00:00:00Z");
    Instant end = Instant.parse("2026-07-01T00:00:00Z");
    when(repository.countTaskDeadlinesBySource(any(), any(), any())).thenReturn(List.of());
    when(repository.countWarningsBySource(any(), any(), any())).thenReturn(List.of());
    when(repository.countBreachesBySource(any(), any(), any())).thenReturn(List.of());

    service(false).generateForTenant(TENANT, JUNE);

    verify(repository).countTaskDeadlinesBySource(TENANT, start, end);
    verify(repository).countProcessDeadlines(TENANT, start, end);
    verify(repository).countWarningsBySource(TENANT, start, end);
    verify(repository).countBreachesBySource(TENANT, start, end);
    verify(repository).topBreachingProcesses(TENANT, start, end, 5);
  }

  @Test
  void returnsTheStoredReportUnchangedOnRerun() {
    SlaMonthlyReport stored =
        new SlaMonthlyReport(
            UUID.randomUUID(),
            TENANT,
            "2026-06",
            Instant.parse("2026-06-01T00:00:00Z"),
            Instant.parse("2026-07-01T00:00:00Z"),
            Instant.parse("2026-06-30T23:00:00Z"),
            new SlaMonthlyReport.Totals(1, 1, 1),
            1.0,
            List.of(),
            List.of());
    when(repository.findByTenantAndMonth(TENANT, JUNE)).thenReturn(Optional.of(stored));

    SlaMonthlyReport result = service(true).generateForTenant(TENANT, JUNE);

    assertThat(result).isSameAs(stored);
    verify(repository, never()).insertIfAbsent(any());
    verify(outbox, never()).publish(any(), any(), any(), any(), any());
  }

  @Test
  void returnsTheWinnerReportWhenAConcurrentInsertConflicts() {
    SlaMonthlyReport winner =
        new SlaMonthlyReport(
            UUID.randomUUID(),
            TENANT,
            "2026-06",
            Instant.parse("2026-06-01T00:00:00Z"),
            Instant.parse("2026-07-01T00:00:00Z"),
            NOW,
            new SlaMonthlyReport.Totals(0, 0, 0),
            0.0,
            List.of(),
            List.of());
    when(repository.findByTenantAndMonth(TENANT, JUNE))
        .thenReturn(Optional.empty())
        .thenReturn(Optional.of(winner));
    when(repository.insertIfAbsent(any())).thenReturn(false);
    when(repository.countTaskDeadlinesBySource(any(), any(), any())).thenReturn(List.of());
    when(repository.countWarningsBySource(any(), any(), any())).thenReturn(List.of());
    when(repository.countBreachesBySource(any(), any(), any())).thenReturn(List.of());

    SlaMonthlyReport result = service(true).generateForTenant(TENANT, JUNE);

    assertThat(result).isEqualTo(winner);
    verify(outbox, never()).publish(any(), any(), any(), any(), any());
  }

  @Test
  void notifiesTenantAdminsWhenNotificationIsEnabled() {
    when(repository.countTaskDeadlinesBySource(any(), any(), any())).thenReturn(List.of());
    when(repository.countWarningsBySource(any(), any(), any())).thenReturn(List.of());
    when(repository.countBreachesBySource(any(), any(), any())).thenReturn(List.of());
    User blank = admin("  ");
    User withEmail = admin("admin@example.com");
    when(users.findByTenantIdAndRoleAndDeletedFalseOrderByCreatedAtAsc(TENANT, Role.TENANT_ADMIN))
        .thenReturn(List.of(blank, withEmail));

    SlaMonthlyReport report = service(true).generateForTenant(TENANT, JUNE);

    @SuppressWarnings("unchecked")
    ArgumentCaptor<Map<String, Object>> payload = ArgumentCaptor.forClass(Map.class);
    verify(outbox)
        .publish(
            eq(TENANT),
            eq("NOTIFICATION"),
            eq(report.id()),
            eq("NOTIFICATION_REQUESTED"),
            payload.capture());
    assertThat(payload.getValue())
        .containsEntry("recipient", "admin@example.com")
        .containsEntry("templateKey", "sla-monthly-report")
        .containsEntry("eventType", "SLA_MONTHLY_REPORT")
        .containsEntry("businessKey", "sla-monthly-report:" + TENANT + ":2026-06")
        .containsEntry("channel", "EMAIL")
        .containsEntry("locale", "en");
    assertThat(String.valueOf(payload.getValue().get("variablesJson")))
        .contains(report.id().toString())
        .contains("2026-06");
  }

  @Test
  void keepsTheReportWhenTheOptionalNotificationFails() {
    when(repository.countTaskDeadlinesBySource(any(), any(), any())).thenReturn(List.of());
    when(repository.countWarningsBySource(any(), any(), any())).thenReturn(List.of());
    when(repository.countBreachesBySource(any(), any(), any())).thenReturn(List.of());
    User withEmail = admin("admin@example.com");
    when(users.findByTenantIdAndRoleAndDeletedFalseOrderByCreatedAtAsc(TENANT, Role.TENANT_ADMIN))
        .thenReturn(List.of(withEmail));
    doThrow(new IllegalStateException("outbox down"))
        .when(outbox)
        .publish(any(), any(), any(), any(), any());

    SlaMonthlyReport report = service(true).generateForTenant(TENANT, JUNE);

    assertThat(report).isNotNull();
    verify(repository).insertIfAbsent(report);
    assertThat(
            registry
                .get(SlaMonthlyReportService.REPORTS_METRIC)
                .tag("result", "notification_failed")
                .counter()
                .count())
        .isEqualTo(1.0);
  }

  @Test
  void fallsBackToEmptyVariablesWhenSerializationFails() {
    when(repository.countTaskDeadlinesBySource(any(), any(), any())).thenReturn(List.of());
    when(repository.countWarningsBySource(any(), any(), any())).thenReturn(List.of());
    when(repository.countBreachesBySource(any(), any(), any())).thenReturn(List.of());
    User withEmail = admin("admin@example.com");
    when(users.findByTenantIdAndRoleAndDeletedFalseOrderByCreatedAtAsc(TENANT, Role.TENANT_ADMIN))
        .thenReturn(List.of(withEmail));
    ObjectMapper failing =
        new ObjectMapper() {
          @Override
          public String writeValueAsString(Object value) throws JsonProcessingException {
            throw new JsonProcessingException("boom") {};
          }
        };

    service(true, failing).generateForTenant(TENANT, JUNE);

    @SuppressWarnings("unchecked")
    ArgumentCaptor<Map<String, Object>> payload = ArgumentCaptor.forClass(Map.class);
    verify(outbox)
        .publish(
            eq(TENANT), eq("NOTIFICATION"), any(), eq("NOTIFICATION_REQUESTED"), payload.capture());
    assertThat(payload.getValue()).containsEntry("variablesJson", "{}");
  }

  @Test
  void normalizesBlankAndNullSourcesToUnknown() {
    when(repository.countTaskDeadlinesBySource(any(), any(), any()))
        .thenReturn(List.of(new SourceCount(null, 1), new SourceCount("  ", 2)));
    when(repository.countWarningsBySource(any(), any(), any())).thenReturn(List.of());
    when(repository.countBreachesBySource(any(), any(), any())).thenReturn(List.of());
    when(repository.topBreachingProcesses(any(), any(), any(), anyInt())).thenReturn(List.of());

    SlaMonthlyReport report = service(false).generateForTenant(TENANT, JUNE);

    assertThat(report.bySource())
        .containsExactly(new SlaMonthlyReport.SourceBreakdown("UNKNOWN", 3, 0, 0));
  }

  @Test
  void throwsWhenTheReportDisappearsAfterAConflictingInsert() {
    when(repository.findByTenantAndMonth(TENANT, JUNE)).thenReturn(Optional.empty());
    when(repository.insertIfAbsent(any())).thenReturn(false);
    when(repository.countTaskDeadlinesBySource(any(), any(), any())).thenReturn(List.of());
    when(repository.countWarningsBySource(any(), any(), any())).thenReturn(List.of());
    when(repository.countBreachesBySource(any(), any(), any())).thenReturn(List.of());

    assertThatThrownBy(() -> service(false).generateForTenant(TENANT, JUNE))
        .isInstanceOf(IllegalStateException.class)
        .hasMessageContaining("disappeared");
  }

  @Test
  void parsesValidMonthsAndRejectsMalformedOnes() {
    SlaMonthlyReportService service = service(false);

    assertThat(service.parseMonth("2026-06")).isEqualTo(JUNE);
    for (String invalid : List.of("2026-13", "2026-6", "202606", "junk", "")) {
      assertThatThrownBy(() -> service.parseMonth(invalid))
          .isInstanceOf(AwapException.class)
          .satisfies(
              error ->
                  assertThat(((AwapException) error).status()).isEqualTo(HttpStatus.BAD_REQUEST))
          .satisfies(
              error ->
                  assertThat(((AwapException) error).errorCode())
                      .isEqualTo(ErrorCode.VALIDATION_FAILED));
    }
    assertThatThrownBy(() -> service.parseMonth(null)).isInstanceOf(AwapException.class);
  }

  @Test
  void requiresTheStoredReportOrThrowsNotFound() {
    SlaMonthlyReportService service = service(false);
    assertThatThrownBy(() -> service.require(TENANT, JUNE))
        .isInstanceOf(AwapException.class)
        .satisfies(
            error -> assertThat(((AwapException) error).status()).isEqualTo(HttpStatus.NOT_FOUND))
        .satisfies(
            error ->
                assertThat(((AwapException) error).errorCode())
                    .isEqualTo(ErrorCode.RESOURCE_NOT_FOUND));

    SlaMonthlyReport stored =
        new SlaMonthlyReport(
            UUID.randomUUID(),
            TENANT,
            "2026-06",
            Instant.parse("2026-06-01T00:00:00Z"),
            Instant.parse("2026-07-01T00:00:00Z"),
            NOW,
            new SlaMonthlyReport.Totals(0, 0, 0),
            0.0,
            List.of(),
            List.of());
    when(repository.findByTenantAndMonth(TENANT, JUNE)).thenReturn(Optional.of(stored));
    assertThat(service.require(TENANT, JUNE)).isEqualTo(stored);
  }

  @Test
  void rendersCsvWithHeaderTotalsSourcesAndProcesses() throws Exception {
    UUID definition = UUID.randomUUID();
    SlaMonthlyReport report =
        new SlaMonthlyReport(
            UUID.randomUUID(),
            TENANT,
            "2026-06",
            Instant.parse("2026-06-01T00:00:00Z"),
            Instant.parse("2026-07-01T00:00:00Z"),
            NOW,
            new SlaMonthlyReport.Totals(6, 3, 2),
            0.5,
            List.of(new SlaMonthlyReport.SourceBreakdown("TASK", 4, 2, 1)),
            List.of(new SlaMonthlyReport.TopProcess(definition, 7)));

    ByteArrayOutputStream output = new ByteArrayOutputStream();
    service(false).writeCsv(report, output);

    String csv = output.toString(StandardCharsets.UTF_8);
    assertThat(csv.lines().toList())
        .containsExactly(
            "month,row_type,key,deadlines,warnings,breaches,breach_rate,breach_count",
            "2026-06,TOTAL," + TENANT + ",6,3,2,0.5,",
            "2026-06,SOURCE,TASK,4,2,1,,",
            "2026-06,PROCESS," + definition + ",,,,," + "7");
  }

  @Test
  void cleansUpReportsOlderThanTheRetentionWindow() {
    when(repository.deleteGeneratedBefore(Instant.parse("2024-07-01T00:00:00Z"))).thenReturn(3);

    int deleted = service(false).cleanupOldReports();

    assertThat(deleted).isEqualTo(3);
    verify(repository).deleteGeneratedBefore(Instant.parse("2024-07-01T00:00:00Z"));
  }

  @Test
  void exposesActiveTenantIds() {
    assertThat(service(false).activeTenantIds()).containsExactly(TENANT);
  }
}
