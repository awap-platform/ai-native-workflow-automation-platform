package com.awap.compliance;

import java.sql.Timestamp;
import java.time.Instant;
import java.util.UUID;
import org.flywaydb.core.Flyway;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.testcontainers.containers.PostgreSQLContainer;

/** Shared PostgreSQL fixture helpers for the compliance test matrix (issue 658). */
final class ComplianceTestSupport {

  private ComplianceTestSupport() {}

  static JdbcTemplate migrate(PostgreSQLContainer<?> postgres) {
    Flyway.configure()
        .dataSource(postgres.getJdbcUrl(), postgres.getUsername(), postgres.getPassword())
        .locations("classpath:db/migration")
        .load()
        .migrate();
    return new JdbcTemplate(
        new DriverManagerDataSource(
            postgres.getJdbcUrl(), postgres.getUsername(), postgres.getPassword()));
  }

  static UUID createTenant(JdbcTemplate admin, String slug, Instant now) {
    UUID id = UUID.randomUUID();
    admin.update(
        "INSERT INTO tenants (id, slug, name, plan, max_users, max_workflows,"
            + " max_ai_calls_per_month, active, created_at, updated_at, deleted)"
            + " VALUES (?, ?, 'Tenant', 'FREE', 10, 10, 1000, true, ?, ?, false)",
        id,
        slug + "-" + id.toString().substring(0, 8),
        Timestamp.from(now),
        Timestamp.from(now));
    return id;
  }

  static UUID user(JdbcTemplate admin, UUID tenant, String email, Instant now) {
    UUID id = UUID.randomUUID();
    admin.update(
        "INSERT INTO users (id, tenant_id, email, password_hash, full_name, role, created_at,"
            + " updated_at, deleted) VALUES (?, ?, ?, 'hash', 'Test User', 'EMPLOYEE', ?, ?, false)",
        id,
        tenant,
        email,
        Timestamp.from(now),
        Timestamp.from(now));
    return id;
  }

  static void ssoIdentity(JdbcTemplate admin, UUID tenant, UUID userId, Instant now) {
    UUID provider = UUID.randomUUID();
    admin.update(
        "INSERT INTO sso_providers (id, tenant_id, protocol, display_name, created_at, updated_at)"
            + " VALUES (?, ?, 'OIDC', ?, ?, ?)",
        provider,
        tenant,
        "Provider " + provider,
        Timestamp.from(now),
        Timestamp.from(now));
    admin.update(
        "INSERT INTO sso_identities (id, tenant_id, provider_id, user_id, external_subject,"
            + " created_at) VALUES (?, ?, ?, ?, ?, ?)",
        UUID.randomUUID(),
        tenant,
        provider,
        userId,
        "external-" + userId,
        Timestamp.from(now));
  }

  static void refreshToken(JdbcTemplate admin, UUID tenant, UUID userId, Instant now) {
    admin.update(
        "INSERT INTO refresh_tokens (id, tenant_id, user_id, token_hash, expires_at, revoked)"
            + " VALUES (?, ?, ?, ?, ?, false)",
        UUID.randomUUID(),
        tenant,
        userId,
        "hash-" + UUID.randomUUID(),
        Timestamp.from(now.plusSeconds(86_400)));
  }

  static UUID task(JdbcTemplate admin, UUID tenant, UUID workflowId, String status, Instant now) {
    UUID id = UUID.randomUUID();
    admin.update(
        "INSERT INTO tasks (id, tenant_id, workflow_instance_id, title, status, version,"
            + " created_at, updated_at, deleted, completed_at) VALUES (?, ?, ?, 'Task', ?, 0, ?, ?, false, ?)",
        id,
        tenant,
        workflowId,
        status,
        Timestamp.from(now),
        Timestamp.from(now),
        status.equals("OPEN") ? null : Timestamp.from(now));
    return id;
  }

  static UUID comment(
      JdbcTemplate admin, UUID tenant, UUID taskId, UUID author, String body, Instant now) {
    UUID id = UUID.randomUUID();
    admin.update(
        "INSERT INTO task_comments (id, tenant_id, task_id, author_id, body, created_at,"
            + " updated_at, deleted) VALUES (?, ?, ?, ?, ?, ?, ?, false)",
        id,
        tenant,
        taskId,
        author,
        body,
        Timestamp.from(now),
        Timestamp.from(now));
    return id;
  }

  static void delivery(
      JdbcTemplate admin, UUID tenant, String dedupeKey, String recipient, Instant now) {
    admin.update(
        "INSERT INTO notification_deliveries (id, tenant_id, dedupe_key, channel, recipient,"
            + " template_key, status, attempts, created_at, updated_at, dedupe_expires_at)"
            + " VALUES (?, ?, ?, 'EMAIL', ?, 'task-assigned', 'SENT', 1, ?, ?, ?)",
        UUID.randomUUID(),
        tenant,
        dedupeKey,
        recipient,
        Timestamp.from(now),
        Timestamp.from(now),
        Timestamp.from(now.plusSeconds(3_600)));
  }

  static UUID copilotSession(
      JdbcTemplate admin, UUID tenant, UUID creator, String title, Instant now) {
    UUID session = UUID.randomUUID();
    admin.update(
        "INSERT INTO copilot_sessions (id, tenant_id, title, created_by, created_at, updated_at,"
            + " archived, expires_at) VALUES (?, ?, ?, ?, ?, ?, false, ?)",
        session,
        tenant,
        title,
        creator,
        Timestamp.from(now),
        Timestamp.from(now),
        Timestamp.from(now.plusSeconds(86_400)));
    return session;
  }

  static void copilotTurn(
      JdbcTemplate admin, UUID tenant, UUID session, String content, Instant now) {
    admin.update(
        "INSERT INTO copilot_turns (id, tenant_id, session_id, sequence, role, content,"
            + " content_hash, created_at) VALUES (?, ?, ?, 0, 'USER', ?, ?, ?)",
        UUID.randomUUID(),
        tenant,
        session,
        content,
        "hash-" + UUID.randomUUID(),
        Timestamp.from(now));
  }

  static void auditEvent(
      JdbcTemplate admin, UUID tenant, UUID subject, String marker, Instant now) {
    admin.update(
        "INSERT INTO organization_audit_events (id, tenant_id, entity_type, entity_id, action,"
            + " old_value, new_value, actor_id, created_at) VALUES (?, ?, 'USER', ?, 'USER_DELETED',"
            + " ?, 'value', ?, ?)",
        UUID.randomUUID(),
        tenant,
        subject,
        marker,
        subject,
        Timestamp.from(now));
  }

  static UUID fileRecord(JdbcTemplate admin, UUID tenant, UUID createdBy, Instant now) {
    UUID id = UUID.randomUUID();
    admin.update(
        "INSERT INTO file_records (id, tenant_id, name, content_type, size, bucket, object_key,"
            + " status, created_at, created_by) VALUES (?, ?, 'note.txt', 'text/plain', 5,"
            + " 'awap-files', ?, 'PROMOTED', ?, ?)",
        id,
        tenant,
        tenant + "/" + id + "/note.txt",
        Timestamp.from(now),
        createdBy);
    return id;
  }

  static UUID workflowInstance(JdbcTemplate admin, UUID tenant, Instant now) {
    UUID id = UUID.randomUUID();
    admin.update(
        "INSERT INTO workflow_instances (id, tenant_id, workflow_definition_id, workflow_version,"
            + " state, version, created_at, updated_at, deleted, retention_hold)"
            + " VALUES (?, ?, ?, 1, 'COMPLETED', 0, ?, ?, true, false)",
        id,
        tenant,
        UUID.randomUUID(),
        Timestamp.from(now),
        Timestamp.from(now));
    return id;
  }

  static UUID submission(
      JdbcTemplate admin,
      UUID tenant,
      UUID workflowId,
      UUID submittedBy,
      String dataJson,
      Instant now) {
    UUID id = UUID.randomUUID();
    admin.update(
        "INSERT INTO form_submissions (id, tenant_id, form_id, workflow_instance_id, data_json,"
            + " submitted_by, created_at, deleted, retention_hold)"
            + " VALUES (?, ?, ?, ?, ?, ?, ?, true, false)",
        id,
        tenant,
        UUID.randomUUID(),
        workflowId,
        dataJson,
        submittedBy,
        Timestamp.from(now));
    return id;
  }

  static UUID attachment(
      JdbcTemplate admin, UUID tenant, UUID taskId, UUID createdBy, Instant now) {
    UUID id = UUID.randomUUID();
    admin.update(
        "INSERT INTO task_attachments (id, tenant_id, task_id, file_id, file_name, scan_status,"
            + " created_by, created_at, deleted, retention_hold)"
            + " VALUES (?, ?, ?, ?, 'f.txt', 'CLEAN', ?, ?, true, false)",
        id,
        tenant,
        taskId,
        UUID.randomUUID(),
        createdBy,
        Timestamp.from(now));
    return id;
  }

  static UUID executionLog(
      JdbcTemplate admin, UUID tenant, UUID workflowId, String payload, Instant now) {
    UUID id = UUID.randomUUID();
    admin.update(
        "INSERT INTO execution_logs (id, tenant_id, workflow_instance_id, node_id, node_type,"
            + " action, payload, created_at) VALUES (?, ?, ?, 'n1', 'TASK', 'EXECUTED', ?, ?)",
        id,
        tenant,
        workflowId,
        payload,
        Timestamp.from(now));
    return id;
  }

  static Seed seedSubject(JdbcTemplate admin, UUID tenant, String email, Instant now) {
    UUID userId = user(admin, tenant, email, now);
    ssoIdentity(admin, tenant, userId, now);
    refreshToken(admin, tenant, userId, now);
    UUID workflow = workflowInstance(admin, tenant, now);
    UUID task = task(admin, tenant, workflow, "COMPLETED", now);
    UUID comment = comment(admin, tenant, task, userId, "reach me at " + email, now);
    UUID attachment = attachment(admin, tenant, task, userId, now);
    UUID submission =
        submission(admin, tenant, workflow, userId, "{\"note\":\"" + email + "\"}", now);
    UUID execution = executionLog(admin, tenant, workflow, "payload " + email, now);
    delivery(admin, tenant, "key-" + userId, email, now);
    UUID session = copilotSession(admin, tenant, userId, "Session " + userId, now);
    copilotTurn(admin, tenant, session, "address " + email, now);
    auditEvent(admin, tenant, userId, email, now);
    UUID file = fileRecord(admin, tenant, userId, now);
    return new Seed(
        userId, file, workflow, submission, task, comment, attachment, execution, session);
  }

  static long count(JdbcTemplate admin, String table, String where, Object... args) {
    Long total =
        admin.queryForObject("SELECT count(*) FROM " + table + " WHERE " + where, Long.class, args);
    return total == null ? 0 : total;
  }

  static long occurrences(JdbcTemplate admin, UUID tenant, String marker) {
    long total = 0;
    total += count(admin, "users", "tenant_id = ? AND email = ?", tenant, marker);
    total +=
        count(
            admin, "task_comments", "tenant_id = ? AND body LIKE '%' || ? || '%'", tenant, marker);
    total +=
        count(admin, "notification_deliveries", "tenant_id = ? AND recipient = ?", tenant, marker);
    total +=
        count(
            admin,
            "copilot_turns",
            "tenant_id = ? AND content LIKE '%' || ? || '%'",
            tenant,
            marker);
    total +=
        count(
            admin,
            "organization_audit_events",
            "tenant_id = ? AND (old_value = ? OR new_value = ?)",
            tenant,
            marker,
            marker);
    total +=
        count(
            admin,
            "erasure_evidence",
            "tenant_id = ? AND table_counts::text LIKE '%' || ? || '%'",
            tenant,
            marker);
    return total;
  }

  record Seed(
      UUID userId,
      UUID fileId,
      UUID workflowId,
      UUID submissionId,
      UUID taskId,
      UUID commentId,
      UUID attachmentId,
      UUID executionLogId,
      UUID copilotSessionId) {}
}
