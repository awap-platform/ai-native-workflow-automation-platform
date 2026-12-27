package com.awap.tenancy.infrastructure;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;

/**
 * The relational purge plan of a tenant (issue 652).
 *
 * <p>The table list is derived from the schema: every table with a {@code tenant_id} column except
 * the tenant row itself and the bookkeeping tables. The order is dependency safe: a table is
 * emitted only once no remaining table has a foreign key to it, so children are purged before their
 * parents. The two retained tables are the append-only erasure evidence and the deletion
 * bookkeeping, which hold no tenant data.
 */
@Repository
public class TenantPurgeRepository {

  /** Tables that are part of the deletion bookkeeping or are retained legal evidence. */
  public static final Set<String> RETAINED_TABLES =
      Set.of(
          "tenants",
          "tenant_deletion_requests",
          "tenant_purge_steps",
          "tenant_deletion_evidence",
          "erasure_evidence");

  private final JdbcTemplate jdbcTemplate;

  public TenantPurgeRepository(JdbcTemplate jdbcTemplate) {
    this.jdbcTemplate = jdbcTemplate;
  }

  /** Tables with a tenant_id column in dependency-safe delete order (children first). */
  public List<String> tenantTables() {
    List<String> tables =
        new ArrayList<>(
            jdbcTemplate.queryForList(
                "SELECT table_name FROM information_schema.columns"
                    + " WHERE table_schema = 'public' AND column_name = 'tenant_id'"
                    + " ORDER BY table_name",
                String.class));
    tables.removeAll(RETAINED_TABLES);
    Map<String, Set<String>> children = new HashMap<>();
    for (String table : tables) {
      children.put(table, new LinkedHashSet<>());
    }
    jdbcTemplate.query(
        "SELECT child.table_name AS child, parent.table_name AS parent"
            + " FROM information_schema.table_constraints fk"
            + " JOIN information_schema.key_column_usage child"
            + "   ON child.constraint_name = fk.constraint_name"
            + "  AND child.constraint_schema = fk.constraint_schema"
            + " JOIN information_schema.referential_constraints rc"
            + "   ON rc.constraint_name = fk.constraint_name"
            + "  AND rc.constraint_schema = fk.constraint_schema"
            + " JOIN information_schema.key_column_usage parent"
            + "   ON parent.constraint_name = rc.unique_constraint_name"
            + "  AND parent.constraint_schema = rc.unique_constraint_schema"
            + " WHERE fk.constraint_type = 'FOREIGN KEY' AND fk.table_schema = 'public'"
            + "   AND child.table_name <> parent.table_name",
        rs -> {
          String child = rs.getString("child");
          String parent = rs.getString("parent");
          if (children.containsKey(parent) && children.containsKey(child)) {
            children.get(parent).add(child);
          }
        });
    List<String> ordered = new ArrayList<>();
    Set<String> remaining = new LinkedHashSet<>(tables);
    while (!remaining.isEmpty()) {
      String ready = null;
      for (String candidate : remaining) {
        if (children.get(candidate).stream().noneMatch(remaining::contains)) {
          ready = candidate;
          break;
        }
      }
      if (ready == null) {
        // A cycle cannot be ordered by the schema alone: fall back to the alphabetical order.
        ready = remaining.iterator().next();
      }
      remaining.remove(ready);
      ordered.add(ready);
    }
    return ordered;
  }

  /** Deletes one tenant table through the guarded definer function and returns the row count. */
  public int purgeTable(UUID tenantId, String table) {
    Integer removed =
        jdbcTemplate.queryForObject(
            "SELECT awap_purge_tenant_table(?, ?)", Integer.class, tenantId, table);
    return removed == null ? 0 : removed;
  }

  /** Keeps the anonymised tenant record; returns the changed row count. */
  public int anonymiseTenant(UUID tenantId) {
    Integer changed =
        jdbcTemplate.queryForObject(
            "SELECT awap_anonymise_deleted_tenant(?)", Integer.class, tenantId);
    return changed == null ? 0 : changed;
  }

  /** Revokes every open refresh token of the tenant before the rows are purged. */
  public int revokeSessions(UUID tenantId) {
    return jdbcTemplate.update(
        "UPDATE refresh_tokens SET revoked = TRUE WHERE tenant_id = ? AND revoked = FALSE",
        tenantId);
  }
}
