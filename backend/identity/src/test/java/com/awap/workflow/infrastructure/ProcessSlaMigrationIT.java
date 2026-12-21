package com.awap.workflow.infrastructure;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.List;
import java.util.Map;
import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

/**
 * Verifies the V72 migration adds the process SLA columns, the bounded target constraint and the
 * deadline index to the real PostgreSQL schema (issue 624).
 */
@Testcontainers(disabledWithoutDocker = true)
class ProcessSlaMigrationIT {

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

  private static List<Map<String, Object>> columns(String table) {
    return admin.queryForList(
        "SELECT column_name, data_type, is_nullable FROM information_schema.columns"
            + " WHERE table_name = ? ORDER BY column_name",
        table);
  }

  private static boolean hasColumn(List<Map<String, Object>> columns, String name) {
    return columns.stream().anyMatch(column -> name.equals(column.get("column_name")));
  }

  @Test
  void addsNullableSlaColumnsToVersionsAndInstances() {
    List<Map<String, Object>> versions = columns("workflow_versions");
    assertThat(hasColumn(versions, "process_sla_target_seconds")).isTrue();
    assertThat(hasColumn(versions, "process_sla_warning_offsets")).isTrue();

    List<Map<String, Object>> instances = columns("workflow_instances");
    assertThat(hasColumn(instances, "sla_deadline_at")).isTrue();
    assertThat(hasColumn(instances, "sla_target_seconds")).isTrue();
    assertThat(hasColumn(instances, "sla_warning_offsets")).isTrue();
    assertThat(hasColumn(instances, "sla_paused_at")).isTrue();
    assertThat(instances)
        .filteredOn(column -> "sla_deadline_at".equals(column.get("column_name")))
        .singleElement()
        .satisfies(
            column -> assertThat(column.get("data_type")).isEqualTo("timestamp with time zone"));
  }

  @Test
  void boundsTheTargetSecondsAndIndexesTheDeadline() {
    String constraint =
        admin.queryForObject(
            "SELECT pg_get_constraintdef(oid) FROM pg_constraint"
                + " WHERE conname = 'workflow_instances_sla_target_range'",
            String.class);
    assertThat(constraint).contains("sla_target_seconds").contains("60").contains("604800");

    Integer constraints =
        admin.queryForObject(
            "SELECT count(*) FROM pg_constraint WHERE conname = 'workflow_instances_sla_target_range'",
            Integer.class);
    assertThat(constraints).isEqualTo(1);

    List<String> indexes =
        admin.queryForList(
            "SELECT indexname FROM pg_indexes WHERE tablename = 'workflow_instances'"
                + " AND indexname = 'idx_workflow_instances_sla_deadline'",
            String.class);
    assertThat(indexes).containsExactly("idx_workflow_instances_sla_deadline");
  }
}
