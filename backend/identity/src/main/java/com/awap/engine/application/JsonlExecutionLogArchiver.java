package com.awap.engine.application;

import com.awap.engine.domain.ExecutionLogRecord;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.nio.file.attribute.PosixFilePermissions;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

/**
 * Appends purged execution logs to a tenant-scoped JSON Lines file (issue 653).
 *
 * <p>The path is derived from the tenant id only ({@code <root>/<tenantId>/execution-logs.jsonl}),
 * so one tenant can never read another tenant's archive. The tenant directory is restricted to
 * owner-only access and the file is created with owner read/write permissions.
 */
@Component
public class JsonlExecutionLogArchiver implements ExecutionLogArchiver {

  private static final String FILE_NAME = "execution-logs.jsonl";

  private final Path archiveRoot;
  private final ObjectMapper objectMapper;

  public JsonlExecutionLogArchiver(
      ObjectMapper objectMapper,
      @Value("${awap.execution-log.retention.archive-path:target/execution-log-archive}")
          String archiveRoot) {
    this.objectMapper = objectMapper;
    this.archiveRoot = Path.of(archiveRoot);
  }

  @Override
  public synchronized void archive(UUID tenantId, List<ExecutionLogRecord> records) {
    Path tenantDirectory = archiveRoot.resolve(tenantId.toString());
    Path archiveFile = tenantDirectory.resolve(FILE_NAME);
    try {
      Files.createDirectories(tenantDirectory);
      Files.setPosixFilePermissions(tenantDirectory, PosixFilePermissions.fromString("rwx------"));
      if (!Files.exists(archiveFile)) {
        Files.createFile(archiveFile);
      }
      Files.setPosixFilePermissions(archiveFile, PosixFilePermissions.fromString("rw-------"));
      StringBuilder lines = new StringBuilder();
      for (ExecutionLogRecord record : records) {
        lines.append(objectMapper.writeValueAsString(toMap(record))).append(System.lineSeparator());
      }
      Files.writeString(
          archiveFile,
          lines.toString(),
          StandardCharsets.UTF_8,
          StandardOpenOption.CREATE,
          StandardOpenOption.APPEND);
    } catch (IOException ex) {
      throw new ExecutionLogArchiveException(
          "Failed to archive execution logs for tenant " + tenantId, ex);
    }
  }

  private static Map<String, Object> toMap(ExecutionLogRecord record) {
    Map<String, Object> row = new LinkedHashMap<>();
    row.put("id", record.id().toString());
    row.put("tenantId", record.tenantId().toString());
    row.put("workflowInstanceId", record.workflowInstanceId().toString());
    row.put("nodeId", record.nodeId());
    row.put("nodeType", record.nodeType());
    row.put("action", record.action());
    row.put("payload", record.payload());
    row.put("createdAt", record.createdAt().toString());
    return row;
  }
}
