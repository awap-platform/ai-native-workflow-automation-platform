package com.awap.retention.application;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.awap.retention.domain.RetentionDataClass;
import com.awap.retention.domain.RetentionRecord;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermissions;
import java.time.Instant;
import java.util.List;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/** Tenant and class scoped JSONL archiving with owner-only permissions (issue 654). */
class JsonlRetentionArchiverTest {

  @TempDir Path tempDir;

  private static RetentionRecord record(String json) {
    return new RetentionRecord(UUID.randomUUID(), json, Instant.parse("2026-12-01T10:00:00Z"));
  }

  @Test
  void writesClassScopedJsonlWithRestrictedPermissions() throws Exception {
    JsonlRetentionArchiver archiver = new JsonlRetentionArchiver(tempDir.toString());
    UUID tenant = UUID.randomUUID();
    UUID other = UUID.randomUUID();

    archiver.archive(
        tenant,
        RetentionDataClass.WORKFLOW_INSTANCE,
        List.of(record("{\"id\":\"a\"}"), record("{\"id\":\"b\"}")));
    archiver.archive(tenant, RetentionDataClass.TASK, List.of(record("{\"id\":\"c\"}")));

    Path tenantDirectory = tempDir.resolve(tenant.toString());
    Path instanceFile = tenantDirectory.resolve("workflow_instance.jsonl");
    Path taskFile = tenantDirectory.resolve("task.jsonl");
    assertThat(Files.readAllLines(instanceFile))
        .containsExactly("{\"id\":\"a\"}", "{\"id\":\"b\"}");
    assertThat(Files.readAllLines(taskFile)).containsExactly("{\"id\":\"c\"}");
    assertThat(Files.getPosixFilePermissions(tenantDirectory))
        .isEqualTo(PosixFilePermissions.fromString("rwx------"));
    assertThat(Files.getPosixFilePermissions(instanceFile))
        .isEqualTo(PosixFilePermissions.fromString("rw-------"));
    assertThat(tempDir.resolve(other.toString())).doesNotExist();
  }

  @Test
  void appendsAcrossBatchesAndThrowsWhenTheRootIsNotADirectory() throws Exception {
    JsonlRetentionArchiver archiver = new JsonlRetentionArchiver(tempDir.toString());
    UUID tenant = UUID.randomUUID();
    archiver.archive(tenant, RetentionDataClass.TASK, List.of(record("{\"id\":\"1\"}")));
    archiver.archive(tenant, RetentionDataClass.TASK, List.of(record("{\"id\":\"2\"}")));
    assertThat(Files.readAllLines(tempDir.resolve(tenant + "/task.jsonl"))).hasSize(2);

    Path notADirectory = tempDir.resolve("file-root");
    Files.writeString(notADirectory, "x");
    JsonlRetentionArchiver broken = new JsonlRetentionArchiver(notADirectory.toString());
    assertThatThrownBy(
            () ->
                broken.archive(tenant, RetentionDataClass.TASK, List.of(record("{\"id\":\"3\"}"))))
        .isInstanceOf(RetentionArchiveException.class)
        .hasMessageContaining("Failed to archive");
  }
}
