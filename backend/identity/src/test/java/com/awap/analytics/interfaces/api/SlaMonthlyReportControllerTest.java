package com.awap.analytics.interfaces.api;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import com.awap.analytics.application.SlaMonthlyReportService;
import com.awap.analytics.domain.SlaMonthlyReport;
import com.awap.analytics.infrastructure.SlaMonthlyReportRepository;
import com.awap.common.api.AwapException;
import com.awap.common.api.ErrorCode;
import com.awap.engine.application.OutboxEventPublisher;
import com.awap.identity.infrastructure.UserRepository;
import com.awap.identity.infrastructure.security.TenantContext;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import java.io.ByteArrayOutputStream;
import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.Instant;
import java.time.YearMonth;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.servlet.mvc.method.annotation.StreamingResponseBody;

/** Monthly SLA report endpoint: JSON, CSV download, validation and tenant isolation (issue 629). */
class SlaMonthlyReportControllerTest {

  private static final UUID TENANT = UUID.randomUUID();
  private static final UUID OTHER_TENANT = UUID.randomUUID();
  private static final UUID USER = UUID.randomUUID();
  private static final Instant NOW = Instant.parse("2026-07-01T01:15:00Z");
  private static final YearMonth JUNE = YearMonth.of(2026, 6);

  private final SlaMonthlyReportRepository repository = mock(SlaMonthlyReportRepository.class);
  private final SlaMonthlyReportService service =
      new SlaMonthlyReportService(
          repository,
          mock(UserRepository.class),
          mock(OutboxEventPublisher.class),
          new SimpleMeterRegistry(),
          new ObjectMapper(),
          false,
          24,
          Clock.fixed(NOW, ZoneOffset.UTC));
  private final SlaMonthlyReportController controller = new SlaMonthlyReportController(service);

  private static SlaMonthlyReport report(UUID tenant) {
    return new SlaMonthlyReport(
        UUID.randomUUID(),
        tenant,
        "2026-06",
        Instant.parse("2026-06-01T00:00:00Z"),
        Instant.parse("2026-07-01T00:00:00Z"),
        NOW,
        new SlaMonthlyReport.Totals(4, 2, 1),
        0.25,
        List.of(new SlaMonthlyReport.SourceBreakdown("TASK", 4, 2, 1)),
        List.of());
  }

  @BeforeEach
  void setUp() {
    TenantContext.set(TENANT, USER, "MEMBER");
  }

  @AfterEach
  void tearDown() {
    TenantContext.clear();
  }

  @Test
  void returnsJsonWithTotalsAndPerSourceBreakdown() {
    SlaMonthlyReport stored = report(TENANT);
    when(repository.findByTenantAndMonth(TENANT, JUNE)).thenReturn(Optional.of(stored));

    SlaMonthlyReport response = controller.report("2026-06").getBody();

    assertThat(response).isEqualTo(stored);
    assertThat(response.totals().breaches()).isEqualTo(1);
    assertThat(response.bySource()).hasSize(1);
  }

  @Test
  void returnsCsvWithTheDocumentedHeaderAndDownloadName() throws Exception {
    when(repository.findByTenantAndMonth(TENANT, JUNE)).thenReturn(Optional.of(report(TENANT)));

    ResponseEntity<StreamingResponseBody> response = controller.csv("2026-06");

    assertThat(response.getHeaders().getFirst(HttpHeaders.CONTENT_DISPOSITION))
        .isEqualTo("attachment; filename=\"awap-sla-monthly-report-2026-06.csv\"");
    ByteArrayOutputStream output = new ByteArrayOutputStream();
    response.getBody().writeTo(output);
    assertThat(output.toString(StandardCharsets.UTF_8))
        .startsWith("month,row_type,key,deadlines,warnings,breaches,breach_rate,breach_count\n")
        .contains("2026-06,TOTAL," + TENANT + ",4,2,1,0.25,");
  }

  @Test
  void returnsNotFoundForAForeignTenantReport() {
    TenantContext.set(OTHER_TENANT, USER, "MEMBER");
    when(repository.findByTenantAndMonth(OTHER_TENANT, JUNE)).thenReturn(Optional.empty());

    assertThatThrownBy(() -> controller.report("2026-06"))
        .isInstanceOf(AwapException.class)
        .satisfies(
            error -> assertThat(((AwapException) error).status()).isEqualTo(HttpStatus.NOT_FOUND))
        .satisfies(
            error ->
                assertThat(((AwapException) error).errorCode())
                    .isEqualTo(ErrorCode.RESOURCE_NOT_FOUND));
  }

  @Test
  void rejectsAnInvalidMonthParameterWithBadRequest() {
    assertThatThrownBy(() -> controller.report("2026-13"))
        .isInstanceOf(AwapException.class)
        .satisfies(
            error -> assertThat(((AwapException) error).status()).isEqualTo(HttpStatus.BAD_REQUEST))
        .satisfies(
            error ->
                assertThat(((AwapException) error).errorCode())
                    .isEqualTo(ErrorCode.VALIDATION_FAILED));
    assertThatThrownBy(() -> controller.csv("2026-6"))
        .isInstanceOf(AwapException.class)
        .satisfies(
            error ->
                assertThat(((AwapException) error).status()).isEqualTo(HttpStatus.BAD_REQUEST));
  }

  @Test
  void rejectsAForeignTenantOnTheCsvPathToo() {
    TenantContext.set(OTHER_TENANT, USER, "MEMBER");
    when(repository.findByTenantAndMonth(any(), any())).thenReturn(Optional.empty());

    assertThatThrownBy(() -> controller.csv("2026-06"))
        .isInstanceOf(AwapException.class)
        .satisfies(
            error -> assertThat(((AwapException) error).status()).isEqualTo(HttpStatus.NOT_FOUND));
  }

  @Test
  void requiresAnAuthenticatedTenantContext() {
    TenantContext.clear();

    assertThatThrownBy(() -> controller.report("2026-06"))
        .isInstanceOf(AwapException.class)
        .satisfies(
            error ->
                assertThat(((AwapException) error).status()).isEqualTo(HttpStatus.UNAUTHORIZED));
  }
}
