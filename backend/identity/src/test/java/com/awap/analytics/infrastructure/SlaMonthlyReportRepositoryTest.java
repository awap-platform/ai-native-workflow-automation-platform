package com.awap.analytics.infrastructure;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.mock;

import com.awap.analytics.domain.SlaMonthlyReport;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.time.Instant;
import java.util.List;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;

/** Serialization failure path of the monthly report repository (issue 629). */
class SlaMonthlyReportRepositoryTest {

  @Test
  void failsLoudlyWhenThePayloadCannotBeSerialized() {
    ObjectMapper failing =
        new ObjectMapper() {
          @Override
          public String writeValueAsString(Object value) throws JsonProcessingException {
            throw new JsonProcessingException("boom") {};
          }
        };
    SlaMonthlyReportRepository repository =
        new SlaMonthlyReportRepository(mock(JdbcTemplate.class), failing);
    SlaMonthlyReport report =
        new SlaMonthlyReport(
            UUID.randomUUID(),
            UUID.randomUUID(),
            "2026-06",
            Instant.parse("2026-06-01T00:00:00Z"),
            Instant.parse("2026-07-01T00:00:00Z"),
            Instant.parse("2026-07-01T01:15:00Z"),
            new SlaMonthlyReport.Totals(0, 0, 0),
            0.0,
            List.of(),
            List.of());

    assertThatThrownBy(() -> repository.insertIfAbsent(report))
        .isInstanceOf(IllegalStateException.class)
        .hasMessageContaining("serialize");
  }

  @Test
  void exposesAggregatedRowRecords() {
    SlaMonthlyReportRepository.SourceCount source =
        new SlaMonthlyReportRepository.SourceCount("TASK", 2);
    SlaMonthlyReportRepository.ProcessBreachCount process =
        new SlaMonthlyReportRepository.ProcessBreachCount(UUID.randomUUID(), 3);

    assertThat(source.source()).isEqualTo("TASK");
    assertThat(source.total()).isEqualTo(2);
    assertThat(process.total()).isEqualTo(3);
  }
}
