// Backup, restore, RPO and dead-man alert policy tests (issue #661).
import assert from "node:assert/strict";
import { readFile } from "node:fs/promises";
import { test } from "node:test";

const RULES = new URL("../alert-rules.yml", import.meta.url);
const ALERTMANAGER = new URL("../alertmanager.yml", import.meta.url);
const CATALOG = new URL("../../grafana/metric-catalog.json", import.meta.url);
const TEST_FILE = new URL("./alert-rules.test.yml", import.meta.url);
const OPS_RUNBOOK = new URL("../../../docs/operations-runbook.md", import.meta.url);
const DR_RUNBOOK = new URL("../../../docs/dr-runbook.md", import.meta.url);

async function text(url) {
  return readFile(url, "utf8");
}

function backupGroup(yaml) {
  const start = yaml.indexOf("  - name: awap-backup-replication");
  assert.ok(start >= 0, "missing awap-backup-replication group");
  return yaml.slice(start);
}

function ruleBlocks(group) {
  return group
    .split(/\n(?=\s+- alert: )/)
    .filter((block) => block.includes("- alert: "))
    .map((block) => block.trim());
}

test("backup, stale-backup, drill-failure and RPO alerts cover the #661 surface", async () => {
  const rules = backupGroup(await text(RULES));
  assert.match(rules, /- alert: AwapBackupJobFailed\n\s+expr: awap_backup_last_run_failed == 1/);
  assert.match(rules, /- alert: AwapBackupMissing\n\s+expr: time\(\) - max\(awap_backup_last_success_timestamp_seconds\) > 93600/);
  assert.match(rules, /- alert: AwapBackupMetricsMissing\n\s+expr: absent_over_time\(awap_backup_last_success_timestamp_seconds\[26h\]\)/);
  assert.match(rules, /- alert: AwapRestoreDrillFailed\n\s+expr: awap_restore_drill_last_run_failed == 1/);
  assert.match(rules, /- alert: AwapRestoreRpoBreach\n\s+expr: awap_restore_drill_measured_rpo_seconds > 900/);
  for (const name of [
    "AwapBackupJobFailed",
    "AwapBackupMissing",
    "AwapBackupMetricsMissing",
    "AwapRestoreDrillFailed",
    "AwapRestoreRpoBreach",
  ]) {
    const block = ruleBlocks(rules).find((entry) => entry.includes(`- alert: ${name}`));
    assert.ok(block, `missing ${name}`);
    assert.match(block, /severity: critical/, `${name} must page as critical`);
    assert.match(block, /service: backup/, `${name} must be grouped by service`);
  }
});

test("backup annotations expose counts and timestamps only and link the O41 runbook", async () => {
  const blocks = ruleBlocks(backupGroup(await text(RULES)));
  assert.ok(blocks.length >= 9);
  for (const block of blocks) {
    const name = block.match(/- alert: (\S+)/)[1];
    const annotations = block.split("annotations:")[1] ?? "";
    assert.match(annotations, /runbook_url: ".*operations-runbook\.md#o41-backup-and-replication-alerts"/, name);
    for (const line of annotations.split("\n")) {
      if (line.includes("runbook_url:")) {
        continue;
      }
      assert.doesNotMatch(line, /password|passwd|secret|token|\//i, `${name}: ${line}`);
    }
  }
});

test("promtool fixtures cover firing, non-firing, boundary and absent-series cases", async () => {
  const fixtures = await text(TEST_FILE);
  for (const alert of [
    "AwapBackupJobFailed",
    "AwapBackupMissing",
    "AwapBackupMetricsMissing",
    "AwapRestoreDrillFailed",
    "AwapRestoreRpoBreach",
  ]) {
    assert.ok(fixtures.includes(`alertname: ${alert}`), `promtool misses ${alert}`);
    assert.ok(fixtures.includes(`alertname: ${alert}\n        exp_alerts: []`), `${alert} needs a negative fixture`);
  }
  assert.match(fixtures, /values: '900x10'[\s\S]*?alertname: AwapRestoreRpoBreach\n\s+exp_alerts: \[\]/);
  assert.match(fixtures, /values: '901x10'[\s\S]*?alertname: AwapRestoreRpoBreach/);
  assert.match(fixtures, /awap_unrelated_probe[\s\S]*?alertname: AwapBackupMetricsMissing/);
  assert.match(fixtures, /eval_time: 25h[\s\S]*?alertname: AwapBackupMissing\n\s+exp_alerts: \[\]/);
});

test("Alertmanager deduplicates grouped alerts by service and alertname", async () => {
  const config = await text(ALERTMANAGER);
  assert.match(config, /group_by:\n\s+- service\n\s+- alertname/);
  assert.match(config, /receiver: default/);
  assert.match(config, /repeat_interval:/);
});

test("every backup and restore alert metric is catalogued and documented", async () => {
  const catalog = new Set(
    JSON.parse(await text(CATALOG)).metrics.map((entry) => entry.name),
  );
  for (const metric of [
    "awap_backup_last_run_failed",
    "awap_backup_last_success_timestamp_seconds",
    "awap_restore_drill_last_run_failed",
    "awap_restore_drill_last_success_timestamp_seconds",
    "awap_restore_drill_last_run_duration_seconds",
    "awap_restore_drill_measured_rpo_seconds",
  ]) {
    assert.ok(catalog.has(metric), `missing catalog metric ${metric}`);
  }
  const ops = await text(OPS_RUNBOOK);
  const dr = await text(DR_RUNBOOK);
  for (const alert of [
    "AwapBackupJobFailed",
    "AwapBackupMissing",
    "AwapBackupMetricsMissing",
    "AwapRestoreDrillFailed",
    "AwapRestoreRpoBreach",
  ]) {
    assert.ok(ops.includes(alert), `operations runbook missing ${alert}`);
    assert.ok(dr.includes(alert), `dr runbook missing ${alert}`);
  }
});
