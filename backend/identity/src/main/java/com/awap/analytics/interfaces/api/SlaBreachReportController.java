package com.awap.analytics.interfaces.api;

import com.awap.analytics.application.SlaBreachReport;
import com.awap.analytics.application.SlaBreachReportService;
import com.awap.common.api.AwapException;
import com.awap.common.api.ErrorCode;
import com.awap.identity.infrastructure.security.TenantContext;
import java.time.Instant;
import java.util.UUID;
import org.springframework.format.annotation.DateTimeFormat;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.servlet.mvc.method.annotation.StreamingResponseBody;

/**
 * Tenant-scoped SLA breach report (issue 627): JSON rows or a streamed CSV export over a UTC
 * half-open range {@code [from, to)}. Gated by the existing analytics report permission ({@code
 * INSTANCE_READ}).
 */
@RestController
@PreAuthorize("hasAuthority('INSTANCE_READ')")
@RequestMapping("/api/v1/analytics")
public class SlaBreachReportController {

  private final SlaBreachReportService reportService;

  public SlaBreachReportController(SlaBreachReportService reportService) {
    this.reportService = reportService;
  }

  @GetMapping(value = "/sla-breaches", produces = MediaType.APPLICATION_JSON_VALUE)
  public ResponseEntity<SlaBreachReport> report(
      @RequestParam @DateTimeFormat(iso = DateTimeFormat.ISO.DATE_TIME) Instant from,
      @RequestParam @DateTimeFormat(iso = DateTimeFormat.ISO.DATE_TIME) Instant to) {
    return ResponseEntity.ok(reportService.report(requireTenantId(), from, to));
  }

  @GetMapping(value = "/sla-breaches", produces = "text/csv")
  public ResponseEntity<StreamingResponseBody> csv(
      @RequestParam @DateTimeFormat(iso = DateTimeFormat.ISO.DATE_TIME) Instant from,
      @RequestParam @DateTimeFormat(iso = DateTimeFormat.ISO.DATE_TIME) Instant to) {
    UUID tenantId = requireTenantId();
    // Validate before the response starts so a bad range is still a 400 Problem Detail.
    reportService.validate(from, to);
    StreamingResponseBody body = output -> reportService.writeCsv(tenantId, from, to, output);
    return ResponseEntity.ok()
        .contentType(MediaType.parseMediaType("text/csv;charset=UTF-8"))
        .header(HttpHeaders.CONTENT_DISPOSITION, "attachment; filename=\"awap-sla-breaches.csv\"")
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
