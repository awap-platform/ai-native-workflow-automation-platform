package com.awap.dr.infrastructure;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.awap.dr.domain.ReErasureFollowUp;
import com.awap.dr.domain.RestoreOverrideAudit;
import java.sql.ResultSet;
import java.sql.Timestamp;
import java.time.Instant;
import java.util.List;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowMapper;

/** Unit contracts of the append-only override audit and follow-up store (issue 655). */
class RestoreOverrideRepositoryTest {

  private static final UUID TENANT = UUID.randomUUID();
  private static final UUID ACTOR = UUID.randomUUID();
  private static final Instant NOW = Instant.parse("2026-12-29T10:00:00Z");
  private static final Instant RESTORE = Instant.parse("2026-12-19T10:00:00Z");
  private static final Instant LATEST = Instant.parse("2026-12-20T10:00:00Z");

  @Test
  void recordsTheAuditRowAndThePendingReErasureFollowUpTogether() {
    JdbcTemplate jdbc = mock(JdbcTemplate.class);
    when(jdbc.update(anyString(), any(Object[].class))).thenReturn(1);
    RestoreOverrideRepository repository = new RestoreOverrideRepository(jdbc);

    UUID followUpId = repository.recordOverride(TENANT, RESTORE, LATEST, ACTOR, "DR emergency");

    assertThat(followUpId).isNotNull();
    verify(jdbc, times(2)).update(anyString(), any(Object[].class));
  }

  @Test
  void readsAuditRowsAndFollowUpState() throws Exception {
    JdbcTemplate jdbc = mock(JdbcTemplate.class);
    ResultSet audit = mock(ResultSet.class);
    UUID auditId = UUID.randomUUID();
    when(audit.getObject("id", UUID.class)).thenReturn(auditId);
    when(audit.getObject("tenant_id", UUID.class)).thenReturn(TENANT);
    when(audit.getObject("actor_id", UUID.class)).thenReturn(ACTOR);
    when(audit.getTimestamp("restore_timestamp")).thenReturn(Timestamp.from(RESTORE));
    when(audit.getTimestamp("latest_erasure_at")).thenReturn(Timestamp.from(LATEST));
    when(audit.getTimestamp("created_at")).thenReturn(Timestamp.from(NOW));
    when(audit.getString("reason")).thenReturn("DR emergency");
    when(jdbc.query(anyString(), any(RowMapper.class), any(Object[].class)))
        .thenAnswer(
            invocation ->
                List.of(
                    ((RowMapper<RestoreOverrideAudit>) invocation.getArgument(1))
                        .mapRow(audit, 0)));

    RestoreOverrideRepository repository = new RestoreOverrideRepository(jdbc);
    List<RestoreOverrideAudit> audits = repository.findAudits(TENANT);

    assertThat(audits)
        .singleElement()
        .satisfies(
            row -> {
              assertThat(row.id()).isEqualTo(auditId);
              assertThat(row.tenantId()).isEqualTo(TENANT);
              assertThat(row.actorId()).isEqualTo(ACTOR);
              assertThat(row.reason()).isEqualTo("DR emergency");
              assertThat(row.restoreTimestamp()).isEqualTo(RESTORE);
              assertThat(row.latestErasureAt()).isEqualTo(LATEST);
              assertThat(row.createdAt()).isEqualTo(NOW);
            });

    UUID followUpId = UUID.randomUUID();
    ResultSet followUp = mock(ResultSet.class);
    when(followUp.getObject("id", UUID.class)).thenReturn(followUpId);
    when(followUp.getObject("override_id", UUID.class)).thenReturn(auditId);
    when(followUp.getObject("tenant_id", UUID.class)).thenReturn(TENANT);
    when(followUp.getString("status")).thenReturn("PENDING");
    when(followUp.getTimestamp("created_at")).thenReturn(Timestamp.from(NOW));
    when(followUp.getTimestamp("completed_at")).thenReturn(null);
    when(jdbc.query(anyString(), any(RowMapper.class), any(Object[].class)))
        .thenAnswer(
            invocation ->
                List.of(
                    ((RowMapper<ReErasureFollowUp>) invocation.getArgument(1))
                        .mapRow(followUp, 0)));
    assertThat(repository.findFollowUp(followUpId))
        .isPresent()
        .get()
        .satisfies(
            row -> {
              assertThat(row.status()).isEqualTo("PENDING");
              assertThat(row.completedAt()).isNull();
            });

    when(followUp.getTimestamp("completed_at")).thenReturn(Timestamp.from(NOW));
    when(jdbc.query(anyString(), any(RowMapper.class), any(Object[].class)))
        .thenAnswer(
            invocation ->
                List.of(
                    ((RowMapper<ReErasureFollowUp>) invocation.getArgument(1))
                        .mapRow(followUp, 0)));
    assertThat(repository.findFollowUp(followUpId))
        .isPresent()
        .get()
        .satisfies(row -> assertThat(row.completedAt()).isEqualTo(NOW));

    when(jdbc.query(anyString(), any(RowMapper.class), any(Object[].class))).thenReturn(List.of());
    assertThat(repository.findFollowUp(followUpId)).isEmpty();
  }

  @Test
  void marksOnlyPendingFollowUpsCompleted() {
    JdbcTemplate jdbc = mock(JdbcTemplate.class);
    RestoreOverrideRepository repository = new RestoreOverrideRepository(jdbc);

    repository.markFollowUpCompleted(UUID.randomUUID(), NOW);

    verify(jdbc)
        .update(org.mockito.ArgumentMatchers.contains("status = 'COMPLETED'"), any(Object[].class));
  }
}
