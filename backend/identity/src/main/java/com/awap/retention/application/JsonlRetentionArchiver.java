package com.awap.retention.application;

import com.awap.retention.domain.RetentionDataClass;
import com.awap.retention.domain.RetentionRecord;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.nio.file.attribute.PosixFilePermissions;
import java.util.List;
import java.util.Locale;
import java.util.UUID;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

/**
 * Appends purged workflow data rows to a tenant-and-class-scoped JSON Lines file (issue 654).
 *
 * <p>The path is {@code <root>/<tenantId>/<class>.jsonl}; the tenant directory is owner-only and
 * the file is created with owner read/write permissions. Each line is the JSON representation of
 * the row produced by PostgreSQL, so the archive keeps the exact column set.
 */
@Component
public class JsonlRetentionArchiver implements RetentionArchiver {

  private final Path archiveRoot;

  public JsonlRetentionArchiver(
      @Value("${awap.retention.workflow-data.archive-path:target/retention-archive}")
          String archiveRoot) {
    this.archiveRoot = Path.of(archiveRoot);
  }

  @Override
  public synchronized void archive(
      UUID tenantId, RetentionDataClass dataClass, List<RetentionRecord> records) {
    Path tenantDirectory = archiveRoot.resolve(tenantId.toString());
    Path archiveFile =
        tenantDirectory.resolve(dataClass.name().toLowerCase(Locale.ROOT) + ".jsonl");
    try {
      Files.createDirectories(tenantDirectory);
      Files.setPosixFilePermissions(tenantDirectory, PosixFilePermissions.fromString("rwx------"));
      if (!Files.exists(archiveFile)) {
        Files.createFile(archiveFile);
      }
      Files.setPosixFilePermissions(archiveFile, PosixFilePermissions.fromString("rw-------"));
      StringBuilder lines = new StringBuilder();
      for (RetentionRecord record : records) {
        lines.append(record.rowJson()).append(System.lineSeparator());
      }
      Files.writeString(
          archiveFile,
          lines.toString(),
          StandardCharsets.UTF_8,
          StandardOpenOption.CREATE,
          StandardOpenOption.APPEND);
    } catch (IOException ex) {
      throw new RetentionArchiveException(
          "Failed to archive " + dataClass + " rows for tenant " + tenantId, ex);
    }
  }
}
