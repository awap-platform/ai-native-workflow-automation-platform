package com.awap.retention.application;

import com.awap.retention.domain.RetentionDataClass;
import com.awap.retention.domain.RetentionRecord;
import java.util.List;
import java.util.UUID;

/** Persists a tenant data class batch durably before deletion (issue 654). */
public interface RetentionArchiver {

  void archive(UUID tenantId, RetentionDataClass dataClass, List<RetentionRecord> records);
}
