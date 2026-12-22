package com.awap.analytics.interfaces.api;

import com.awap.analytics.application.SlaMonthlyReportService;
import com.awap.analytics.domain.SlaMonthlyReport;
import com.awap.common.api.AwapException;
import com.awap.common.api.ErrorCode;
import com.awap.identity.infrastructure.security.TenantContext;
import java.time.YearMonth;
import java.util.UUID;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.servlet.mvc.method.annotation.StreamingResponseBody;

/**
 * Tenant-scoped monthly SLA report download (issue 629): JSON by default or CSV when the request
 * accepts {@code text/csv}. The month path segment must be a UTC {@code YYYY-MM} month. Reports of
 * another tenant resolve to 404 because every query is tenant-filtered under forced RLS.
 */
@RestController
@PreAuthorize("hasAuthority('INSTANCE_READ')")
@RequestMapping("/api/v1/analytics/sla-monthly-reports")
public class SlaMonthlyReportController {

  private final SlaMonthlyReportService reportService;

  public SlaMonthlyReportController(SlaMonthlyReportService reportService) {
    this.reportService = reportService;
  }

  @GetMapping(value = "/{month}", produces = MediaType.APPLICATION_JSON_VALUE)
  public ResponseEntity<SlaMonthlyReport> report(@PathVariable String month) {
    UUID tenantId = requireTenantId();
    YearMonth parsed = reportService.parseMonth(month);
    return ResponseEntity.ok(reportService.require(tenantId, parsed));
  }

  @GetMapping(value = "/{month}", produces = "text/csv")
  public ResponseEntity<StreamingResponseBody> csv(@PathVariable String month) {
    UUID tenantId = requireTenantId();
    YearMonth parsed = reportService.parseMonth(month);
    SlaMonthlyReport report = reportService.require(tenantId, parsed);
    StreamingResponseBody body = output -> reportService.writeCsv(report, output);
    return ResponseEntity.ok()
        .contentType(MediaType.parseMediaType("text/csv;charset=UTF-8"))
        .header(
            HttpHeaders.CONTENT_DISPOSITION,
            "attachment; filename=\"awap-sla-monthly-report-" + parsed + ".csv\"")
        .body(body);
  }

  private static UUID requireTenantId() {
    return TenantContext.current()
        .map(TenantContext.Context::tenantId)
        .orElseThrow(
            () ->
                new AwapException(
                    ErrorCode.UNAUTHORIZED,
                    HttpStatus.UNAUTHORIZED,
                    "Authentication is required."));
  }
}
