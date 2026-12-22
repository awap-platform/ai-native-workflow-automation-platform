package com.awap.analytics.application;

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
import io.micrometer.core.instrument.MeterRegistry;
import java.io.IOException;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.time.YearMonth;
import java.time.ZoneOffset;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.TreeMap;
import java.util.UUID;
import java.util.regex.Pattern;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/**
 * Generates, stores and renders immutable monthly SLA reports (issue 629).
 *
 * <p>A report covers one UTC calendar month as a half-open interval {@code [monthStart,
 * nextMonthStart)}. Deadlines come from {@code tasks.escalate_at} and {@code
 * workflow_instances.sla_deadline_at}, warnings from the durable {@code sla_notification_dedupes}
 * markers and breaches from {@code sla_breaches}. The unique tenant/month key makes the generation
 * idempotent: an existing report is returned unchanged and never regenerated. Optional admin
 * notification reuses the existing notification pipeline; a notification failure never removes the
 * stored report.
 */
@Service
public class SlaMonthlyReportService {

  public static final String REPORTS_METRIC = "awap.sla.monthly.reports";
  public static final String DURATION_METRIC = "awap.sla.monthly.report.duration";
  static final String TEMPLATE_KEY = "sla-monthly-report";
  static final String CSV_HEADER =
      "month,row_type,key,deadlines,warnings,breaches,breach_rate,breach_count";
  static final int TOP_PROCESS_LIMIT = 5;

  private static final Pattern MONTH_PATTERN = Pattern.compile("^\\d{4}-(0[1-9]|1[0-2])$");
  private static final Logger log = LoggerFactory.getLogger(SlaMonthlyReportService.class);

  private final SlaMonthlyReportRepository repository;
  private final UserRepository userRepository;
  private final OutboxEventPublisher outboxEventPublisher;
  private final MeterRegistry meterRegistry;
  private final ObjectMapper objectMapper;
  private final Clock clock;
  private final boolean notifyEnabled;
  private final int retentionMonths;

  @Autowired
  public SlaMonthlyReportService(
      SlaMonthlyReportRepository repository,
      UserRepository userRepository,
      OutboxEventPublisher outboxEventPublisher,
      MeterRegistry meterRegistry,
      ObjectMapper objectMapper,
      @Value("${awap.sla.monthly-report-notify:false}") boolean notifyEnabled,
      @Value("${awap.sla.monthly-report-retention-months:24}") int retentionMonths) {
    this(
        repository,
        userRepository,
        outboxEventPublisher,
        meterRegistry,
        objectMapper,
        notifyEnabled,
        retentionMonths,
        Clock.systemUTC());
  }

  public SlaMonthlyReportService(
      SlaMonthlyReportRepository repository,
      UserRepository userRepository,
      OutboxEventPublisher outboxEventPublisher,
      MeterRegistry meterRegistry,
      ObjectMapper objectMapper,
      boolean notifyEnabled,
      int retentionMonths,
      Clock clock) {
    this.repository = repository;
    this.userRepository = userRepository;
    this.outboxEventPublisher = outboxEventPublisher;
    this.meterRegistry = meterRegistry;
    this.objectMapper = objectMapper;
    this.notifyEnabled = notifyEnabled;
    this.retentionMonths = retentionMonths;
    this.clock = clock;
  }

  /** List of tenants eligible for monthly report generation. */
  @Transactional(readOnly = true)
  public List<UUID> activeTenantIds() {
    return repository.findActiveTenantIds();
  }

  /**
   * Returns the stored report for the tenant and month, generating it when absent. A rerun returns
   * the stored report unchanged because the insert conflicts on the tenant/month unique key.
   */
  @Transactional
  public SlaMonthlyReport generateForTenant(UUID tenantId, YearMonth month) {
    Instant started = clock.instant();
    Optional<SlaMonthlyReport> existing = repository.findByTenantAndMonth(tenantId, month);
    if (existing.isPresent()) {
      recordSuccess(started);
      return existing.get();
    }
    SlaMonthlyReport candidate = aggregate(tenantId, month, started);
    boolean inserted = repository.insertIfAbsent(candidate);
    SlaMonthlyReport stored;
    if (inserted) {
      stored = candidate;
    } else {
      stored =
          repository
              .findByTenantAndMonth(tenantId, month)
              .orElseThrow(
                  () ->
                      new IllegalStateException(
                          "Monthly SLA report disappeared after a conflicting insert."));
    }
    if (inserted && notifyEnabled) {
      notifyAdmins(stored);
    }
    recordSuccess(started);
    return stored;
  }

  /** Aggregates deadlines, warnings and breaches for the UTC month from durable tables. */
  SlaMonthlyReport aggregate(UUID tenantId, YearMonth month, Instant generatedAt) {
    Instant from = periodStart(month);
    Instant to = periodStart(month.plusMonths(1));
    Map<String, long[]> bySource = new TreeMap<>();

    for (SourceCount count : repository.countTaskDeadlinesBySource(tenantId, from, to)) {
      bySource.computeIfAbsent(normalizeSource(count.source()), key -> new long[3])[0] +=
          count.total();
    }
    long processDeadlines = repository.countProcessDeadlines(tenantId, from, to);
    if (processDeadlines > 0) {
      bySource.computeIfAbsent("PROCESS", key -> new long[3])[0] += processDeadlines;
    }
    for (SourceCount count : repository.countWarningsBySource(tenantId, from, to)) {
      bySource.computeIfAbsent(normalizeSource(count.source()), key -> new long[3])[1] +=
          count.total();
    }
    for (SourceCount count : repository.countBreachesBySource(tenantId, from, to)) {
      bySource.computeIfAbsent(normalizeSource(count.source()), key -> new long[3])[2] +=
          count.total();
    }

    long deadlines = 0;
    long warnings = 0;
    long breaches = 0;
    List<SlaMonthlyReport.SourceBreakdown> breakdown = new java.util.ArrayList<>();
    for (Map.Entry<String, long[]> entry : bySource.entrySet()) {
      long[] counts = entry.getValue();
      breakdown.add(
          new SlaMonthlyReport.SourceBreakdown(entry.getKey(), counts[0], counts[1], counts[2]));
      deadlines += counts[0];
      warnings += counts[1];
      breaches += counts[2];
    }
    double breachRate = deadlines == 0 ? 0.0 : (double) breaches / deadlines;
    List<SlaMonthlyReport.TopProcess> topProcesses =
        repository.topBreachingProcesses(tenantId, from, to, TOP_PROCESS_LIMIT).stream()
            .map(SlaMonthlyReportService::toTopProcess)
            .toList();
    return new SlaMonthlyReport(
        UUID.randomUUID(),
        tenantId,
        month.toString(),
        from,
        to,
        generatedAt,
        new SlaMonthlyReport.Totals(deadlines, warnings, breaches),
        breachRate,
        breakdown,
        topProcesses);
  }

  /** Parses a strict {@code YYYY-MM} month parameter or rejects it with a 400 error. */
  public YearMonth parseMonth(String monthParam) {
    if (monthParam == null || !MONTH_PATTERN.matcher(monthParam).matches()) {
      throw new AwapException(
          ErrorCode.VALIDATION_FAILED,
          HttpStatus.BAD_REQUEST,
          "month must use the YYYY-MM format.");
    }
    return YearMonth.parse(monthParam);
  }

  /** Returns the stored report or a 404 when the caller's tenant has no report for the month. */
  @Transactional(readOnly = true)
  public SlaMonthlyReport require(UUID tenantId, YearMonth month) {
    return repository
        .findByTenantAndMonth(tenantId, month)
        .orElseThrow(
            () ->
                new AwapException(
                    ErrorCode.RESOURCE_NOT_FOUND,
                    HttpStatus.NOT_FOUND,
                    "Monthly SLA report not found for " + month + "."));
  }

  /** Streams the stored report as CSV with a documented header and TOTAL/SOURCE/PROCESS rows. */
  public void writeCsv(SlaMonthlyReport report, OutputStream output) throws IOException {
    StringBuilder csv = new StringBuilder();
    csv.append(CSV_HEADER).append('\n');
    csv.append(
        String.join(
            ",",
            report.month(),
            "TOTAL",
            report.tenantId().toString(),
            Long.toString(report.totals().deadlines()),
            Long.toString(report.totals().warnings()),
            Long.toString(report.totals().breaches()),
            Double.toString(report.breachRate()),
            ""));
    csv.append('\n');
    for (SlaMonthlyReport.SourceBreakdown row : report.bySource()) {
      csv.append(
          String.join(
              ",",
              report.month(),
              "SOURCE",
              row.source(),
              Long.toString(row.deadlines()),
              Long.toString(row.warnings()),
              Long.toString(row.breaches()),
              "",
              ""));
      csv.append('\n');
    }
    for (SlaMonthlyReport.TopProcess process : report.topProcesses()) {
      csv.append(
          String.join(
              ",",
              report.month(),
              "PROCESS",
              process.workflowDefinitionId().toString(),
              "",
              "",
              "",
              "",
              Long.toString(process.breaches())));
      csv.append('\n');
    }
    output.write(csv.toString().getBytes(StandardCharsets.UTF_8));
    output.flush();
  }

  /** Removes report artifacts older than the configured retention window. */
  @Transactional
  public int cleanupOldReports() {
    Instant cutoff = periodStart(YearMonth.now(clock).minusMonths(retentionMonths));
    return repository.deleteGeneratedBefore(cutoff);
  }

  private void notifyAdmins(SlaMonthlyReport report) {
    List<User> admins =
        userRepository
            .findByTenantIdAndRoleAndDeletedFalseOrderByCreatedAtAsc(
                report.tenantId(), Role.TENANT_ADMIN)
            .stream()
            .filter(user -> user.getEmail() != null && !user.getEmail().isBlank())
            .toList();
    for (User admin : admins) {
      try {
        publishNotification(report, admin.getEmail());
      } catch (RuntimeException ex) {
        meterRegistry.counter(REPORTS_METRIC, "result", "notification_failed").increment();
        log.warn(
            "Monthly SLA report notification failed for tenant {} month {}: {}",
            report.tenantId(),
            report.month(),
            ex.getMessage());
        return;
      }
    }
  }

  private void publishNotification(SlaMonthlyReport report, String recipientEmail) {
    Map<String, String> variables = new LinkedHashMap<>();
    variables.put("month", report.month());
    variables.put("reportId", report.id().toString());
    variables.put("deadlines", Long.toString(report.totals().deadlines()));
    variables.put("warnings", Long.toString(report.totals().warnings()));
    variables.put("breaches", Long.toString(report.totals().breaches()));
    variables.put("breachRate", Double.toString(report.breachRate()));
    variables.put("link", "/analytics?report=" + report.id());
    Map<String, Object> payload = new LinkedHashMap<>();
    payload.put("tenantId", report.tenantId().toString());
    payload.put("recipient", recipientEmail);
    payload.put("channel", "EMAIL");
    payload.put("templateKey", TEMPLATE_KEY);
    payload.put("locale", "en");
    payload.put("variablesJson", toJson(variables));
    payload.put("businessKey", TEMPLATE_KEY + ":" + report.tenantId() + ":" + report.month());
    payload.put("eventType", "SLA_MONTHLY_REPORT");
    outboxEventPublisher.publish(
        report.tenantId(), "NOTIFICATION", report.id(), "NOTIFICATION_REQUESTED", payload);
  }

  private String toJson(Map<String, String> variables) {
    try {
      return objectMapper.writeValueAsString(variables);
    } catch (JsonProcessingException ex) {
      return "{}";
    }
  }

  private void recordSuccess(Instant started) {
    meterRegistry.counter(REPORTS_METRIC, "result", "success").increment();
    meterRegistry.timer(DURATION_METRIC).record(Duration.between(started, clock.instant()));
  }

  static Instant periodStart(YearMonth month) {
    LocalDate first = month.atDay(1);
    return first.atStartOfDay(ZoneOffset.UTC).toInstant();
  }

  private static SlaMonthlyReport.TopProcess toTopProcess(ProcessBreachCount row) {
    return new SlaMonthlyReport.TopProcess(row.workflowDefinitionId(), row.total());
  }

  private static String normalizeSource(String raw) {
    if (raw == null || raw.isBlank()) {
      return "UNKNOWN";
    }
    return raw.trim().toUpperCase(Locale.ROOT);
  }
}
