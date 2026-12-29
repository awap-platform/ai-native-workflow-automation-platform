package com.awap.dr.infrastructure;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import java.sql.ResultSet;
import java.sql.Timestamp;
import java.time.Instant;
import java.util.Arrays;
import java.util.List;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowMapper;

/** Unit contracts of the erasure watermark queries (issue 655). */
class ErasureWindowRepositoryTest {

  private static final UUID TENANT = UUID.randomUUID();
  private static final Instant ERASED_AT = Instant.parse("2026-12-20T10:00:00Z");

  @Test
  void returnsTheLatestErasureAcrossBothEvidenceTables() throws Exception {
    JdbcTemplate jdbc = mock(JdbcTemplate.class);
    ResultSet rs = mock(ResultSet.class);
    when(rs.getTimestamp("max")).thenReturn(Timestamp.from(ERASED_AT));
    when(jdbc.query(anyString(), any(RowMapper.class), any(), any()))
        .thenAnswer(
            invocation ->
                List.of(((RowMapper<Timestamp>) invocation.getArgument(1)).mapRow(rs, 0)));

    ErasureWindowRepository repository = new ErasureWindowRepository(jdbc);

    assertThat(repository.latestErasureAt(TENANT)).contains(ERASED_AT);
  }

  @Test
  void returnsEmptyWhenThereIsNoEvidenceOrTheMarkerIsNull() {
    JdbcTemplate jdbc = mock(JdbcTemplate.class);
    ErasureWindowRepository repository = new ErasureWindowRepository(jdbc);
    when(jdbc.query(anyString(), any(RowMapper.class), any(), any())).thenReturn(List.of());
    assertThat(repository.latestErasureAt(TENANT)).isEmpty();

    when(jdbc.query(anyString(), any(RowMapper.class), any(), any()))
        .thenReturn(Arrays.asList((Timestamp) null));
    assertThat(repository.latestErasureAt(TENANT)).isEmpty();
  }

  @Test
  void priorErasureRequestsMakeMissingEvidenceFailClosed() {
    JdbcTemplate jdbc = mock(JdbcTemplate.class);
    ErasureWindowRepository repository = new ErasureWindowRepository(jdbc);
    when(jdbc.queryForObject(anyString(), eq(Integer.class), any(Object[].class)))
        .thenReturn(2, 0, null);

    assertThat(repository.hasPriorErasureRequests(TENANT)).isTrue();
    assertThat(repository.hasPriorErasureRequests(TENANT)).isFalse();
    assertThat(repository.hasPriorErasureRequests(TENANT)).isFalse();
  }
}
