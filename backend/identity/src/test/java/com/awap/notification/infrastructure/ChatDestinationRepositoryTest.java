package com.awap.notification.infrastructure;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import com.awap.notification.application.DeviceTokenProtector;
import com.awap.notification.domain.ChatDestination;
import com.awap.notification.domain.NotificationChannel;
import java.sql.ResultSet;
import java.sql.Timestamp;
import java.time.Instant;
import java.util.List;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowMapper;

class ChatDestinationRepositoryTest {

  private static final UUID ID = UUID.randomUUID();
  private static final UUID TENANT = UUID.randomUUID();
  private static final Instant NOW = Instant.parse("2026-06-01T09:00:00Z");
  private static final String URL = "https://hooks.slack.com/services/T000/B000/secret";

  private final JdbcTemplate jdbc = mock(JdbcTemplate.class);
  private final DeviceTokenProtector protector = new DeviceTokenProtector("repo-test-key");
  private final ChatDestinationRepository repository =
      new ChatDestinationRepository(jdbc, protector);

  @SuppressWarnings("unchecked")
  private ResultSet row() throws Exception {
    ResultSet rs = mock(ResultSet.class);
    when(rs.getObject("id", UUID.class)).thenReturn(ID);
    when(rs.getObject("tenant_id", UUID.class)).thenReturn(TENANT);
    when(rs.getString("channel")).thenReturn("SLACK");
    when(rs.getString("name")).thenReturn("Alerts");
    when(rs.getString("webhook_ciphertext")).thenReturn(protector.protect(URL));
    when(rs.getBoolean("enabled")).thenReturn(true);
    when(rs.getTimestamp("created_at")).thenReturn(Timestamp.from(NOW));
    when(rs.getTimestamp("updated_at")).thenReturn(Timestamp.from(NOW));
    when(rs.getTimestamp("deleted_at")).thenReturn(null);
    return rs;
  }

  @SuppressWarnings("unchecked")
  private void stubQuery() throws Exception {
    ResultSet rs = row();
    when(jdbc.query(anyString(), any(RowMapper.class), any(Object[].class)))
        .thenAnswer(
            invocation ->
                List.of(((RowMapper<ChatDestination>) invocation.getArgument(1)).mapRow(rs, 0)));
  }

  @Test
  void readsListsResolvesAndWritesEncryptedDestinations() throws Exception {
    ResultSet rs = row();
    when(jdbc.query(anyString(), any(RowMapper.class), any(Object[].class)))
        .thenAnswer(
            invocation ->
                List.of(((RowMapper<ChatDestination>) invocation.getArgument(1)).mapRow(rs, 0)));

    List<ChatDestination> rows = repository.findByTenantId(TENANT);
    assertThat(rows)
        .singleElement()
        .satisfies(
            row -> {
              assertThat(row.webhookUrl()).isEqualTo(URL);
              assertThat(row.channel()).isEqualTo(NotificationChannel.SLACK);
              assertThat(row.deleted()).isFalse();
            });
    assertThat(repository.findByIdAndTenantId(ID, TENANT)).isPresent();

    ResultSet active = mock(ResultSet.class);
    when(active.getString("webhook_ciphertext")).thenReturn(protector.protect(URL));
    when(jdbc.query(anyString(), any(RowMapper.class), any(Object[].class)))
        .thenAnswer(
            invocation ->
                List.of(((RowMapper<String>) invocation.getArgument(1)).mapRow(active, 0)));
    assertThat(repository.findActiveWebhook(TENANT, NotificationChannel.SLACK)).contains(URL);

    ChatDestination destination =
        new ChatDestination(
            ID, TENANT, NotificationChannel.SLACK, "Alerts", URL, true, NOW, NOW, null);
    repository.insert(destination, UUID.randomUUID());
    repository.update(destination, UUID.randomUUID());
    repository.softDelete(ID, TENANT, UUID.randomUUID(), NOW);
  }

  @Test
  void returnsEmptyWhenNoRowMatches() {
    when(jdbc.query(anyString(), any(RowMapper.class), any(Object[].class))).thenReturn(List.of());
    assertThat(repository.findByTenantId(TENANT)).isEmpty();
    assertThat(repository.findByIdAndTenantId(ID, TENANT)).isEmpty();
    assertThat(repository.findActiveWebhook(TENANT, NotificationChannel.TEAMS)).isEmpty();
  }
}
