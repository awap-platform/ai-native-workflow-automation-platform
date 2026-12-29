#!/usr/bin/env node
// Backup metadata age scan against the erasure window (issue 655).
//
// Scans the backup artifacts (and their .metadata.json sidecars) in a directory, resolves each
// restore point and reports every backup that would restore data erased afterwards. Writes
// Prometheus gauges and exits non-zero on any violation or missing required metadata.

import { existsSync, readdirSync, statSync, writeFileSync } from "node:fs";
import { join } from "node:path";
import process from "node:process";
import { pathToFileURL } from "node:url";

import {
  checkRestoreWindow,
  loadErasureWindowFile,
  resolveRestoreTimestamp,
} from "./lib/restore-window.mjs";

const BACKUP_SUFFIXES = [".dump.gz.gpg", ".dump.gz", ".dump"];

function parseArgs(argv) {
  const args = {
    backupDir: null,
    erasureWindowFile: null,
    requireMetadata: false,
    metricsOut: null,
  };
  for (let index = 0; index < argv.length; index += 1) {
    const flag = argv[index];
    switch (flag) {
      case "--backup-dir":
        args.backupDir = argv[++index];
        break;
      case "--erasure-window-file":
        args.erasureWindowFile = argv[++index];
        break;
      case "--require-metadata":
        args.requireMetadata = true;
        break;
      case "--metrics-out":
        args.metricsOut = argv[++index];
        break;
      default:
        throw new Error(`unknown option ${flag}`);
    }
  }
  if (!args.backupDir) {
    throw new Error("--backup-dir is required");
  }
  return args;
}

function isBackup(name) {
  return BACKUP_SUFFIXES.some((suffix) => name.endsWith(suffix));
}

export function scanBackupDir({
  backupDir,
  erasureWindow = null,
  metadataExpected = false,
}) {
  const names = readdirSync(backupDir)
    .filter(isBackup)
    .sort();
  const violations = [];
  const backups = [];
  for (const name of names) {
    const file = join(backupDir, name);
    const restoreTimestamp = resolveRestoreTimestamp({ backupFile: file });
    const decision = checkRestoreWindow({
      restoreTimestamp,
      tenantId: erasureWindow?.tenantId ?? null,
      erasureWindow,
      metadataExpected,
    });
    backups.push({ file: name, restoreTimestamp, decision });
    if (!decision.allowed) {
      violations.push({
        file: name,
        restoreTimestamp,
        reason: decision.reason,
        message: decision.message ?? null,
      });
    }
  }
  return { backups, violations };
}

export function renderMetrics({ scanned, violations }) {
  return [
    "# HELP awap_restore_window_violations_total Backups whose restore point predates the latest erasure.",
    "# TYPE awap_restore_window_violations_total gauge",
    `awap_restore_window_violations_total ${violations}`,
    "# HELP awap_restore_window_backups_scanned_total Backup artifacts scanned against the erasure window.",
    "# TYPE awap_restore_window_backups_scanned_total gauge",
    `awap_restore_window_backups_scanned_total ${scanned}`,
    "",
  ].join("\n");
}

export function run(argv = process.argv.slice(2)) {
  let args;
  try {
    args = parseArgs(argv);
  } catch (error) {
    process.stderr.write(`restore-window-audit: ${error.message}\n`);
    return 2;
  }
  if (!existsSync(args.backupDir) || !statSync(args.backupDir).isDirectory()) {
    process.stderr.write(`restore-window-audit: backup dir ${args.backupDir} is missing\n`);
    return 2;
  }
  let result;
  try {
    const erasureWindow = loadErasureWindowFile(args.erasureWindowFile, {
      requireMetadata: args.requireMetadata,
    });
    result = scanBackupDir({
      backupDir: args.backupDir,
      erasureWindow,
      metadataExpected: args.requireMetadata,
    });
  } catch (error) {
    process.stderr.write(`restore-window-audit: ${error.message}\n`);
    return 2;
  }
  if (args.metricsOut) {
    writeFileSync(
      args.metricsOut,
      renderMetrics({
        scanned: result.backups.length,
        violations: result.violations.length,
      }),
      "utf8",
    );
  }
  for (const violation of result.violations) {
    process.stderr.write(
      `restore-window-audit: VIOLATION ${violation.file} at ${violation.restoreTimestamp}: ${violation.reason}${violation.message ? ` - ${violation.message}` : ""}\n`,
    );
  }
  process.stdout.write(
    `restore-window-audit: scanned ${result.backups.length} backup(s), ${result.violations.length} violation(s)\n`,
  );
  return result.violations.length > 0 ? 1 : 0;
}

if (process.argv[1] && import.meta.url === pathToFileURL(process.argv[1]).href) {
  process.exitCode = run();
}
