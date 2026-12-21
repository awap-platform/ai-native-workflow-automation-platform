package com.awap.analytics.interfaces.api;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.awap.analytics.application.SlaBreachReport;
import com.awap.analytics.application.SlaBreachReportService;
import com.awap.analytics.domain.SlaBreachRecord;
import com.awap.analytics.infrastructure.SlaBreachRepository;
import com.awap.common.api.AwapException;
import com.awap.common.api.ErrorCode;
import com.awap.identity.infrastructure.security.TenantContext;
import java.io.ByteArrayOutputStream;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.List;
import java.util.UUID;
import java.util.function.Consumer;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.servlet.mvc.method.annotation.StreamingResponseBody;

/** Report endpoint: JSON rows, streamed CSV, validation and tenant isolation (issue 627). */
class SlaBreachReportControllerTest {

  private static final UUID TENANT = UUID.randomUUID();
  private static final UUID OTHER_TENANT = UUID.randomUUID();
  private static final UUID USER = UUID.randomUUID();
  private static final Instant FROM = Instant.parse("2026-06-01T00:00:00Z");
  private static final Instant TO = Instant.parse("2026-06-02T00:00:00Z");

  private final SlaBreachRepository repository = mock(SlaBreachRepository.class);
  private final SlaBreachReportService service = new SlaBreachReportService(repository);
  private final SlaBreachReportController controller = new SlaBreachReportController(service);

  @BeforeEach
  void setUp() {
    TenantContext.set(TENANT, USER, "MEMBER");
  }

  @AfterEach
  void tearDown() {
    TenantContext.clear();
  }

  private SlaBreachRecord breach(UUID tenantId, UUID taskId, Instant detectedAt) {
    return new SlaBreachRecord(
        UUID.randomUUID(),
        tenantId,
        "TASK:" + taskId + ":" + detectedAt.toEpochMilli(),
        "TASK",
        taskId,
        taskId,
        UUID.randomUUID(),
        "TASK",
        "MEDIUM",
        300L,
        Instant.parse("2026-06-01T09:58:00Z"),
        detectedAt,
        120_000L);
  }

  @Test
  void returnsJsonRowsForTheRequestedUtcRange() {
    UUID taskId = UUID.randomUUID();
    SlaBreachRecord row = breach(TENANT, taskId, Instant.parse("2026-06-01T10:00:00Z"));
    when(repository.findReport(TENANT, FROM, TO, 10_000)).thenReturn(List.of(row));
    when(repository.countReport(TENANT, FROM, TO)).thenReturn(1L);

    SlaBreachReport report = controller.report(FROM, TO).getBody();

    assertThat(report).isNotNull();
    assertThat(report.from()).isEqualTo(FROM);
    assertThat(report.to()).isEqualTo(TO);
    assertThat(report.total()).isEqualTo(1L);
    assertThat(report.rows()).hasSize(1);
    assertThat(report.rows().getFirst().taskId()).isEqualTo(taskId);
    assertThat(report.rows().getFirst().source()).isEqualTo("TASK");
    assertThat(report.rows().getFirst().severity()).isEqualTo("MEDIUM");
    assertThat(report.rows().getFirst().detectedAt())
        .isEqualTo(Instant.parse("2026-06-01T10:00:00Z"));
  }

  @Test
  void returnsAnEmptyListForARangeWithNoBreaches() {
    when(repository.findReport(TENANT, FROM, TO, 10_000)).thenReturn(List.of());
    when(repository.countReport(TENANT, FROM, TO)).thenReturn(0L);

    SlaBreachReport report = controller.report(FROM, TO).getBody();

    assertThat(report).isNotNull();
    assertThat(report.rows()).isEmpty();
    assertThat(report.total()).isZero();
  }

  @Test
  void streamsCsvWithAHeaderAndOneRowPerBreach() throws Exception {
    UUID firstTask = UUID.randomUUID();
    UUID secondTask = UUID.randomUUID();
    SlaBreachRecord first = breach(TENANT, firstTask, Instant.parse("2026-06-01T10:00:00Z"));
    SlaBreachRecord second = breach(TENANT, secondTask, Instant.parse("2026-06-01T11:00:00Z"));
    doAnswer(
            invocation -> {
              @SuppressWarnings("unchecked")
              Consumer<SlaBreachRecord> consumer = invocation.getArgument(4);
              consumer.accept(first);
              consumer.accept(second);
              return null;
            })
        .when(repository)
        .streamReport(eq(TENANT), eq(FROM), eq(TO), eq(10_000), any());

    ResponseEntity<StreamingResponseBody> response = controller.csv(FROM, TO);

    assertThat(response.getStatusCode()).isEqualTo(HttpStatus.OK);
    assertThat(response.getHeaders().getContentType().toString()).startsWith("text/csv");
    assertThat(response.getHeaders().getFirst(HttpHeaders.CONTENT_DISPOSITION))
        .contains("awap-sla-breaches.csv");
    ByteArrayOutputStream out = new ByteArrayOutputStream();
    response.getBody().writeTo(out);
    String csv = out.toString(StandardCharsets.UTF_8);
    String[] lines = csv.split("\n");
    assertThat(lines[0])
        .isEqualTo(
            "detected_at,scope,subject_id,task_id,workflow_instance_id,source,severity,"
                + "target_seconds,deadline_at,overdue_ms");
    assertThat(lines).hasSize(3);
    assertThat(lines[1]).startsWith("2026-06-01T10:00:00Z,TASK,").contains(firstTask.toString());
    assertThat(lines[2]).contains(secondTask.toString());
  }

  @Test
  void rejectsAnInvertedRangeWithA400() {
    assertThatThrownBy(() -> controller.report(TO, FROM))
        .isInstanceOf(AwapException.class)
        .satisfies(
            ex -> {
              assertThat(((AwapException) ex).status()).isEqualTo(HttpStatus.BAD_REQUEST);
              assertThat(((AwapException) ex).getMessage()).contains("from must be before to.");
            });
    assertThatThrownBy(() -> controller.csv(TO, TO))
        .isInstanceOfSatisfying(
            AwapException.class, ex -> assertThat(ex.status()).isEqualTo(HttpStatus.BAD_REQUEST));
    verify(repository, never()).findReport(any(), any(), any(), anyInt());
  }

  @Test
  void rejectsAnOversizedRangeWithA400ProblemDetail() {
    Instant tooLate = FROM.plusSeconds(366L * 24 * 3600 + 1);

    assertThatThrownBy(() -> controller.report(FROM, tooLate))
        .isInstanceOfSatisfying(
            AwapException.class,
            ex -> {
              assertThat(ex.status()).isEqualTo(HttpStatus.BAD_REQUEST);
              assertThat(ex.errorCode()).isEqualTo(ErrorCode.VALIDATION_FAILED);
              assertThat(ex.getMessage()).contains("must not exceed 366 days");
            });
    assertThatThrownBy(() -> controller.csv(FROM, tooLate))
        .isInstanceOfSatisfying(
            AwapException.class, ex -> assertThat(ex.status()).isEqualTo(HttpStatus.BAD_REQUEST));
  }

  @Test
  void hidesAnotherTenantsRowsAndReturnsZeroTotalsForAForeignTenant() {
    TenantContext.set(OTHER_TENANT, USER, "MEMBER");
    when(repository.findReport(OTHER_TENANT, FROM, TO, 10_000)).thenReturn(List.of());
    when(repository.countReport(OTHER_TENANT, FROM, TO)).thenReturn(0L);

    SlaBreachReport report = controller.report(FROM, TO).getBody();

    assertThat(report).isNotNull();
    assertThat(report.rows()).isEmpty();
    assertThat(report.total()).isZero();
    verify(repository).findReport(eq(OTHER_TENANT), eq(FROM), eq(TO), eq(10_000));
    verify(repository, never()).findReport(eq(TENANT), any(), any(), anyInt());
    verify(repository, never()).countReport(eq(TENANT), any(), any());
  }

  @Test
  void requiresAnAuthenticatedTenant() {
    TenantContext.clear();

    assertThatThrownBy(() -> controller.report(FROM, TO))
        .isInstanceOfSatisfying(
            AwapException.class, ex -> assertThat(ex.status()).isEqualTo(HttpStatus.UNAUTHORIZED));
    assertThatThrownBy(() -> controller.csv(FROM, TO))
        .isInstanceOfSatisfying(
            AwapException.class, ex -> assertThat(ex.status()).isEqualTo(HttpStatus.UNAUTHORIZED));
  }

  @Test
  void rejectsMissingRangeBoundsWithA400() {
    assertThatThrownBy(() -> service.validate(null, TO))
        .isInstanceOfSatisfying(
            AwapException.class,
            ex -> {
              assertThat(ex.status()).isEqualTo(HttpStatus.BAD_REQUEST);
              assertThat(ex.getMessage()).contains("from and to are required.");
            });
    assertThatThrownBy(() -> service.validate(FROM, null))
        .isInstanceOfSatisfying(
            AwapException.class, ex -> assertThat(ex.status()).isEqualTo(HttpStatus.BAD_REQUEST));
  }

  @Test
  void wrapsAWriteFailureWhileStreamingCsv() {
    SlaBreachRecord row = breach(TENANT, UUID.randomUUID(), Instant.parse("2026-06-01T10:00:00Z"));
    doAnswer(
            invocation -> {
              @SuppressWarnings("unchecked")
              Consumer<SlaBreachRecord> consumer = invocation.getArgument(4);
              consumer.accept(row);
              return null;
            })
        .when(repository)
        .streamReport(eq(TENANT), eq(FROM), eq(TO), eq(10_000), any());
    java.io.OutputStream failing =
        new java.io.OutputStream() {
          private int writes;

          @Override
          public void write(int b) throws java.io.IOException {
            if (++writes > 1) {
              throw new java.io.IOException("client disconnected");
            }
          }

          @Override
          public void write(byte[] b, int off, int len) throws java.io.IOException {
            if (++writes > 1) {
              throw new java.io.IOException("client disconnected");
            }
          }
        };

    assertThatThrownBy(() -> service.writeCsv(TENANT, FROM, TO, failing))
        .isInstanceOf(java.io.UncheckedIOException.class)
        .hasMessageContaining("client disconnected");
  }
}
