package com.awap.engine.application;

import com.awap.engine.domain.ExecutionLogRecord;
import java.util.List;
import java.util.UUID;

/** Persists execution-log rows durably before they are purged, preserving the audit trail. */
public interface ExecutionLogArchiver {

  void archive(UUID tenantId, List<ExecutionLogRecord> records);
}
