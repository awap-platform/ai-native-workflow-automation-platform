#!/usr/bin/env node
// Restore erasure-window gate (issue 655).
//
// Resolves the backup restore point (explicit timestamp, sidecar metadata or file mtime), compares
// it with the tenant's latest completed erasure and exits non-zero when the restore would
// resurrect erased data unless an audited override is configured.

import process from "node:process";
import { pathToFileURL } from "node:url";

import {
  appendOverrideAudit,
  checkRestoreWindow,
  loadErasureWindowFile,
  resolveRestoreTimestamp,
} from "./lib/restore-window.mjs";

function parseArgs(argv) {
  const args = {
    backupFile: null,
    restoreTimestamp: null,
    metadataFile: null,
    erasureWindowFile: null,
    tenantId: null,
    requireMetadata: false,
    allowOverride: false,
    overrideActor: null,
    overrideReason: null,
    overrideAuditFile: null,
  };
  for (let index = 0; index < argv.length; index += 1) {
    const flag = argv[index];
    switch (flag) {
      case "--backup-file":
        args.backupFile = argv[++index];
        break;
      case "--restore-timestamp":
        args.restoreTimestamp = argv[++index];
        break;
      case "--metadata-file":
        args.metadataFile = argv[++index];
        break;
      case "--erasure-window-file":
        args.erasureWindowFile = argv[++index];
        break;
      case "--tenant":
        args.tenantId = argv[++index];
        break;
      case "--require-metadata":
        args.requireMetadata = true;
        break;
      case "--allow-override":
        args.allowOverride = true;
        break;
      case "--override-actor":
        args.overrideActor = argv[++index];
        break;
      case "--override-reason":
        args.overrideReason = argv[++index];
        break;
      case "--override-audit-file":
        args.overrideAuditFile = argv[++index];
        break;
      default:
        throw new Error(`unknown option ${flag}`);
    }
  }
  if (!args.backupFile && !args.restoreTimestamp) {
    throw new Error("--backup-file or --restore-timestamp is required");
  }
  return args;
}

export function run(argv = process.argv.slice(2)) {
  let args;
  try {
    args = parseArgs(argv);
  } catch (error) {
    process.stderr.write(`restore-window: ${error.message}\n`);
    return 2;
  }
  let decision;
  try {
    const restoreTimestamp = args.restoreTimestamp
      ? args.restoreTimestamp
      : resolveRestoreTimestamp({
          backupFile: args.backupFile,
          metadataFile: args.metadataFile,
        });
    const erasureWindow = loadErasureWindowFile(args.erasureWindowFile, {
      tenantId: args.tenantId,
      requireMetadata: args.requireMetadata,
    });
    decision = checkRestoreWindow({
      restoreTimestamp,
      tenantId: args.tenantId,
      erasureWindow,
      metadataExpected: args.requireMetadata,
      allowOverride: args.allowOverride,
      overrideActor: args.overrideActor,
      overrideReason: args.overrideReason,
      auditWriter: args.overrideAuditFile ? appendOverrideAudit(args.overrideAuditFile) : null,
    });
  } catch (error) {
    process.stderr.write(`restore-window: ${error.message}\n`);
    return 2;
  }
  process.stdout.write(`${JSON.stringify(decision)}\n`);
  if (!decision.allowed) {
    process.stderr.write(
      `restore-window: ALERT ${decision.reason}${decision.message ? ` - ${decision.message}` : ""}\n`,
    );
    return 1;
  }
  return 0;
}

if (process.argv[1] && import.meta.url === pathToFileURL(process.argv[1]).href) {
  process.exitCode = run();
}
