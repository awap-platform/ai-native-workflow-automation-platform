package com.awap.engine.application;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.awap.engine.domain.ExecutionLogRecord;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermissions;
import java.time.Instant;
import java.util.List;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/** Tenant-scoped JSONL archiving and owner-only file permissions (issue 653). */
class JsonlExecutionLogArchiverTest {

  private static final Instant CREATED_AT = Instant.parse("2026-12-01T10:00:00Z");

  @TempDir Path tempDir;

  private static ExecutionLogRecord record(UUID tenant, UUID id) {
    return new ExecutionLogRecord(
        id, tenant, UUID.randomUUID(), "node-1", "TASK", "NODE_COMPLETED", "{\"k\":1}", CREATED_AT);
  }

  @Test
  void writesTenantScopedJsonlWithRestrictedPermissions() throws Exception {
    JsonlExecutionLogArchiver archiver =
        new JsonlExecutionLogArchiver(new ObjectMapper(), tempDir.toString());
    UUID tenant = UUID.randomUUID();
    UUID other = UUID.randomUUID();
    UUID firstId = UUID.randomUUID();
    UUID secondId = UUID.randomUUID();

    archiver.archive(tenant, List.of(record(tenant, firstId), record(tenant, secondId)));

    Path tenantDirectory = tempDir.resolve(tenant.toString());
    Path file = tenantDirectory.resolve("execution-logs.jsonl");
    List<String> lines = Files.readAllLines(file);
    assertThat(lines).hasSize(2);
    assertThat(lines.get(0)).contains(firstId.toString()).contains(tenant.toString());
    assertThat(lines.get(1)).contains(secondId.toString());
    assertThat(Files.getPosixFilePermissions(tenantDirectory))
        .isEqualTo(PosixFilePermissions.fromString("rwx------"));
    assertThat(Files.getPosixFilePermissions(file))
        .isEqualTo(PosixFilePermissions.fromString("rw-------"));
    assertThat(tempDir.resolve(other.toString())).doesNotExist();
  }

  @Test
  void appendsAcrossBatchesAndThrowsOnAnUnwritableRoot() throws Exception {
    JsonlExecutionLogArchiver archiver =
        new JsonlExecutionLogArchiver(new ObjectMapper(), tempDir.toString());
    UUID tenant = UUID.randomUUID();
    archiver.archive(tenant, List.of(record(tenant, UUID.randomUUID())));
    archiver.archive(tenant, List.of(record(tenant, UUID.randomUUID())));
    assertThat(Files.readAllLines(tempDir.resolve(tenant + "/execution-logs.jsonl"))).hasSize(2);

    Path notADirectory = tempDir.resolve("file-root");
    Files.writeString(notADirectory, "x");
    JsonlExecutionLogArchiver broken =
        new JsonlExecutionLogArchiver(new ObjectMapper(), notADirectory.toString());
    assertThatThrownBy(() -> broken.archive(tenant, List.of(record(tenant, UUID.randomUUID()))))
        .isInstanceOf(ExecutionLogArchiveException.class)
        .hasMessageContaining("Failed to archive");
  }
}
