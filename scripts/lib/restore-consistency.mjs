// Pure restored-data consistency checks for the restore drill (issue 646).

export const TABLE_NAME = /^[a-z_][a-z0-9_]*$/;
export const PATH_COMPONENT = TABLE_NAME;
export const MD5 = /^[a-f0-9]{32}$/;

export function validateConsistencyManifest(manifest) {
  const errors = [];
  if (manifest === null || typeof manifest !== "object" || Array.isArray(manifest)) {
    throw new Error("consistency manifest must be an object");
  }
  if (typeof manifest.schemaVersion !== "string" || manifest.schemaVersion.trim() === "") {
    errors.push("consistency manifest requires a schemaVersion string");
  }
  if (
    manifest.tables === null ||
    typeof manifest.tables !== "object" ||
    Array.isArray(manifest.tables) ||
    Object.keys(manifest.tables).length === 0
  ) {
    errors.push("consistency manifest requires a non-empty tables object");
    return errors;
  }
  for (const [table, expected] of Object.entries(manifest.tables)) {
    if (!TABLE_NAME.test(table)) {
      errors.push(`invalid table name in manifest: ${table}`);
      continue;
    }
    if (!expected || typeof expected !== "object" || Array.isArray(expected)) {
      errors.push(`invalid expected entry for table ${table}`);
      continue;
    }
    if (!Number.isInteger(expected.rows) || expected.rows < 0) {
      errors.push(`expected row count for ${table} must be a non-negative integer`);
    }
    if (typeof expected.checksum !== "string" || !MD5.test(expected.checksum)) {
      errors.push(`expected checksum for ${table} must be a 32 character md5 hex string`);
    }
  }
  return errors;
}

export function compareRestoredData(manifest, actual) {
  const manifestErrors = validateConsistencyManifest(manifest);
  if (manifestErrors.length > 0) {
    throw new Error(manifestErrors.join("; "));
  }
  if (actual === null || typeof actual !== "object" || Array.isArray(actual)) {
    throw new Error("actual restored data snapshot must be an object");
  }
  const errors = [];
  if (actual.schemaVersion !== manifest.schemaVersion) {
    errors.push(
      `schema version mismatch: expected ${manifest.schemaVersion}, found ${actual.schemaVersion}`,
    );
  }
  const actualTables = actual.tables ?? {};
  for (const [table, expected] of Object.entries(manifest.tables)) {
    const found = actualTables[table];
    if (!found) {
      errors.push(`missing table: ${table}`);
      continue;
    }
    if (found.rows !== expected.rows) {
      errors.push(
        `row count mismatch for ${table}: expected ${expected.rows}, found ${found.rows}`,
      );
    }
    if (found.checksum !== expected.checksum) {
      errors.push(
        `checksum mismatch for ${table}: expected ${expected.checksum}, found ${found.checksum}`,
      );
    }
  }
  for (const table of Object.keys(actualTables)) {
    if (!Object.hasOwn(manifest.tables, table)) {
      errors.push(`unexpected table in restored data: ${table}`);
    }
  }
  return { ok: errors.length === 0, errors };
}

export function assertRestoredConsistency(manifest, actual) {
  const result = compareRestoredData(manifest, actual);
  if (!result.ok) {
    throw new Error(result.errors.join("; "));
  }
  return true;
}
