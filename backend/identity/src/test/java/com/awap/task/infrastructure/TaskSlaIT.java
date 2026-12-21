package com.awap.task.infrastructure;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.List;
import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

/**
 * Verifies the V73 migration adds the task SLA source and target columns, the bounded check
 * constraints and the reporting index to the real PostgreSQL schema (issue 625).
 */
@Testcontainers(disabledWithoutDocker = true)
class TaskSlaIT {

  @Container
  static final PostgreSQLContainer<?> POSTGRES =
      new PostgreSQLContainer<>("postgres:16-alpine").withDatabaseName("awap");

  private static JdbcTemplate admin;

  @BeforeAll
  static void migrate() {
    Flyway.configure()
        .dataSource(POSTGRES.getJdbcUrl(), POSTGRES.getUsername(), POSTGRES.getPassword())
        .locations("classpath:db/migration")
        .load()
        .migrate();
    admin =
        new JdbcTemplate(
            new DriverManagerDataSource(
                POSTGRES.getJdbcUrl(), POSTGRES.getUsername(), POSTGRES.getPassword()));
  }

  private static List<String> columns(String table) {
    return admin.queryForList(
        "SELECT column_name FROM information_schema.columns WHERE table_name = ?",
        String.class,
        table);
  }

  private static String constraint(String name) {
    return admin.queryForObject(
        "SELECT pg_get_constraintdef(oid) FROM pg_constraint WHERE conname = ?",
        String.class,
        name);
  }

  @Test
  void addsTheSlaSourceAndTargetColumns() {
    List<String> tasks = columns("tasks");
    assertThat(tasks).contains("sla_source", "sla_target_minutes", "escalate_at");
  }

  @Test
  void constrainsTheSourceValuesAndTargetRange() {
    assertThat(constraint("tasks_sla_source_check")).contains("APPROVAL", "TASK", "MANUAL");
    assertThat(constraint("tasks_sla_target_minutes_range"))
        .contains("sla_target_minutes")
        .contains("1")
        .contains("10080");
  }

  @Test
  void indexesTheSourceForReportingAndKeepsTheDeadlineIndex() {
    List<String> indexes =
        admin.queryForList(
            "SELECT indexname FROM pg_indexes WHERE tablename = 'tasks' AND indexname IN (?, ?)",
            String.class,
            "idx_tasks_sla_source",
            "idx_tasks_escalation_pending");
    assertThat(indexes).contains("idx_tasks_sla_source", "idx_tasks_escalation_pending");
  }
}
