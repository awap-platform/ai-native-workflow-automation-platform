package com.awap.privacy.infrastructure;

import java.util.List;
import java.util.UUID;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;

/**
 * The table statements of a subject erasure (issue 651).
 *
 * <p>Every statement is scoped by {@code tenant_id} and by the subject id (or the subject's e-mail
 * address for notification deliveries, which carry no user id), so a request can never touch
 * another tenant's or another subject's rows. Hard deletes remove the personal row; anonymisation
 * keeps the aggregate row and replaces the personal fields with a sentinel.
 */
@Repository
public class SubjectErasureRepository {

  private final JdbcTemplate jdbcTemplate;

  public SubjectErasureRepository(JdbcTemplate jdbcTemplate) {
    this.jdbcTemplate = jdbcTemplate;
  }

  /** Replaces the subject's e-mail recipient in notification deliveries with an opaque value. */
  public int anonymiseNotifications(UUID tenantId, UUID subjectId, String replacement) {
    return jdbcTemplate.update(
        "UPDATE notification_deliveries SET recipient = ?"
            + " WHERE tenant_id = ?"
            + " AND recipient IN (SELECT email FROM users WHERE tenant_id = ? AND id = ?)",
        replacement,
        tenantId,
        tenantId,
        subjectId);
  }

  public int deleteRefreshTokens(UUID tenantId, UUID subjectId) {
    return jdbcTemplate.update(
        "DELETE FROM refresh_tokens WHERE tenant_id = ? AND user_id = ?", tenantId, subjectId);
  }

  public int deleteSsoIdentities(UUID tenantId, UUID subjectId) {
    return jdbcTemplate.update(
        "DELETE FROM sso_identities WHERE tenant_id = ? AND user_id = ?", tenantId, subjectId);
  }

  public int anonymiseTaskComments(UUID tenantId, UUID subjectId, UUID anonymisedActor) {
    return jdbcTemplate.update(
        "UPDATE task_comments SET author_id = ?, body = '[erased]'"
            + " WHERE tenant_id = ? AND author_id = ?",
        anonymisedActor,
        tenantId,
        subjectId);
  }

  public int deleteCopilotTurns(UUID tenantId, UUID subjectId) {
    return jdbcTemplate.update(
        "DELETE FROM copilot_turns"
            + " WHERE tenant_id = ?"
            + " AND session_id IN (SELECT id FROM copilot_sessions WHERE tenant_id = ? AND created_by = ?)",
        tenantId,
        tenantId,
        subjectId);
  }

  public int anonymiseCopilotSessions(UUID tenantId, UUID subjectId, UUID anonymisedActor) {
    return jdbcTemplate.update(
        "UPDATE copilot_sessions SET created_by = ?, title = 'erased session'"
            + " WHERE tenant_id = ? AND created_by = ?",
        anonymisedActor,
        tenantId,
        subjectId);
  }

  public int deleteUser(UUID tenantId, UUID subjectId) {
    return jdbcTemplate.update(
        "DELETE FROM users WHERE tenant_id = ? AND id = ?", tenantId, subjectId);
  }

  /**
   * Redacts the subject's audit rows through the definer function: the actor and free-form values
   * are removed and the row stays for the legal retention obligation.
   */
  public int redactAuditEvents(UUID tenantId, UUID subjectId) {
    Integer redacted =
        jdbcTemplate.queryForObject(
            "SELECT awap_redact_subject_audit(?, ?)", Integer.class, tenantId, subjectId);
    return redacted == null ? 0 : redacted;
  }

  public List<UUID> findOwnedFileIds(UUID tenantId, UUID subjectId) {
    return jdbcTemplate.query(
        "SELECT id FROM file_records WHERE tenant_id = ? AND created_by = ? ORDER BY id",
        (rs, rowNum) -> rs.getObject("id", UUID.class),
        tenantId,
        subjectId);
  }
}
