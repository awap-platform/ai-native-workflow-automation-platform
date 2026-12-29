package com.awap.retention.infrastructure;

import com.awap.retention.domain.RetentionDataClass;
import com.awap.retention.domain.TenantRetentionPolicy;
import java.sql.Timestamp;
import java.util.EnumMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;

/**
 * Tenant retention policy overrides (issue 654).
 *
 * <p>Request-path reads and writes go through the RLS-scoped table under the caller's tenant
 * context; the scheduler reads overrides through the definer list helper because it runs without a
 * tenant session.
 */
@Repository
public class RetentionPolicyRepository {

  private static final String COLUMNS =
      "tenant_id, data_class, retention_days, updated_by, updated_at";

  private final JdbcTemplate jdbcTemplate;

  public RetentionPolicyRepository(JdbcTemplate jdbcTemplate) {
    this.jdbcTemplate = jdbcTemplate;
  }

  public Optional<TenantRetentionPolicy> find(UUID tenantId, RetentionDataClass dataClass) {
    List<TenantRetentionPolicy> rows =
        jdbcTemplate.query(
            "SELECT "
                + COLUMNS
                + " FROM tenant_retention_policies WHERE tenant_id = ? AND data_class = ?",
            (rs, rowNum) ->
                new TenantRetentionPolicy(
                    rs.getObject("tenant_id", UUID.class),
                    RetentionDataClass.valueOf(rs.getString("data_class")),
                    rs.getInt("retention_days"),
                    rs.getObject("updated_by", UUID.class),
                    rs.getTimestamp("updated_at").toInstant()),
            tenantId,
            dataClass.name());
    return rows.stream().findFirst();
  }

  public List<TenantRetentionPolicy> findByTenant(UUID tenantId) {
    return jdbcTemplate.query(
        "SELECT "
            + COLUMNS
            + " FROM tenant_retention_policies WHERE tenant_id = ? ORDER BY data_class",
        (rs, rowNum) ->
            new TenantRetentionPolicy(
                rs.getObject("tenant_id", UUID.class),
                RetentionDataClass.valueOf(rs.getString("data_class")),
                rs.getInt("retention_days"),
                rs.getObject("updated_by", UUID.class),
                rs.getTimestamp("updated_at").toInstant()),
        tenantId);
  }

  public void upsert(TenantRetentionPolicy policy) {
    jdbcTemplate.update(
        "INSERT INTO tenant_retention_policies ("
            + COLUMNS
            + ") VALUES (?, ?, ?, ?, ?)"
            + " ON CONFLICT (tenant_id, data_class) DO UPDATE SET"
            + " retention_days = EXCLUDED.retention_days,"
            + " updated_by = EXCLUDED.updated_by,"
            + " updated_at = EXCLUDED.updated_at",
        policy.tenantId(),
        policy.dataClass().name(),
        policy.retentionDays(),
        policy.updatedBy(),
        Timestamp.from(policy.updatedAt()));
  }

  /** All overrides of one tenant via the definer list helper, for scheduler use. */
  public Map<RetentionDataClass, Integer> findOverrides(UUID tenantId) {
    Map<RetentionDataClass, Integer> overrides = new EnumMap<>(RetentionDataClass.class);
    jdbcTemplate.query(
        "SELECT data_class, retention_days FROM awap_list_tenant_retention_policies(?)",
        rs -> {
          overrides.put(
              RetentionDataClass.valueOf(rs.getString("data_class")), rs.getInt("retention_days"));
        },
        tenantId);
    return overrides;
  }

  /** One tenant override in days, or null when the class uses its default. */
  public Integer findOverrideDays(UUID tenantId, RetentionDataClass dataClass) {
    return jdbcTemplate.queryForObject(
        "SELECT awap_tenant_retention_days(?, ?)", Integer.class, tenantId, dataClass.name());
  }
}
