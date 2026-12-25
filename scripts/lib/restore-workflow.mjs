// Structural checks for the mandatory restore drill workflow (issue 639).

export function validateRestoreWorkflow(workflow) {
  const errors = [];
  const jobs = workflow?.jobs ?? {};
  const drill = jobs["restore-drill"];
  if (!drill) {
    return ["restore-drill job is missing"];
  }
  if (JSON.stringify(workflow).includes("continue-on-error")) {
    errors.push("continue-on-error must not appear in the restore drill workflow");
  }
  const steps = Array.isArray(drill.steps) ? drill.steps : [];
  const nameOf = (step) => String(step?.name ?? "");
  const fetchIndex = steps.findIndex((step) => /fetch.*backup/i.test(nameOf(step)));
  const drillIndex = steps.findIndex((step) => /run restore drill/i.test(nameOf(step)));
  const secretsIndex = steps.findIndex((step) => /backup credentials/i.test(nameOf(step)));
  if (secretsIndex === -1) errors.push("backup credential preflight step is missing");
  if (fetchIndex === -1) errors.push("backup fetch step is missing");
  if (drillIndex === -1) errors.push("restore drill step is missing");
  if (fetchIndex !== -1 && drillIndex !== -1 && fetchIndex > drillIndex) {
    errors.push("backup fetch step must precede the restore drill");
  }
  if (secretsIndex !== -1 && fetchIndex !== -1 && secretsIndex > fetchIndex) {
    errors.push("backup credential preflight must precede the backup fetch");
  }
  if (fetchIndex !== -1) {
    const run = String(steps[fetchIndex].run ?? "");
    if (!run.includes("scripts/fetch-drill-backup.sh")) {
      errors.push("backup fetch step must invoke scripts/fetch-drill-backup.sh");
    }
    if (/\$\{\{\s*inputs\./.test(JSON.stringify(steps[fetchIndex]))) {
      errors.push("backup fetch step must not accept an untrusted bucket path input");
    }
    const env = steps[fetchIndex].env ?? {};
    if (env.DRILL_BUCKET_PREFIX !== undefined && env.DRILL_BUCKET_PREFIX !== "awap-drill-backups/drills") {
      errors.push("backup fetch prefix must stay inside the awap-drill-backups/drills drill bucket");
    }
  }
  if (drillIndex !== -1) {
    const drillStep = steps[drillIndex];
    const run = String(drillStep.run ?? "");
    if (!run.includes("scripts/restore-drill.sh")) {
      errors.push("restore drill step must invoke scripts/restore-drill.sh");
    }
    const drillEnv = drillStep.env ?? {};
    if (
      drillEnv.BACKUP_ENCRYPTION_KEY !== "${{ secrets.DRILL_BACKUP_ENCRYPTION_KEY }}" ||
      drillEnv.REQUIRE_ENCRYPTED_BACKUP !== "1"
    ) {
      errors.push("restore drill step must decrypt with DRILL_BACKUP_ENCRYPTION_KEY and require encrypted backups");
    }
  }
  const uploadIndex = steps.findIndex((step) => /upload.*evidence/i.test(nameOf(step)));
  if (uploadIndex === -1) {
    errors.push("evidence upload step is missing");
  } else {
    const upload = steps[uploadIndex];
    const uses = String(upload.uses ?? "");
    if (!uses.startsWith("actions/upload-artifact@")) {
      errors.push("evidence upload step must use actions/upload-artifact");
    }
    if (upload.if !== "always()") {
      errors.push("evidence upload must be unconditional (if: always())");
    }
    if (/success\(\)|failure\(\)/.test(String(upload.if ?? ""))) {
      errors.push("evidence upload must not be success-only or failure-only");
    }
    if (uploadIndex <= drillIndex) {
      errors.push("evidence upload must follow the restore drill");
    }
    const paths = String(upload.with?.path ?? "");
    if (!paths.includes("docs/release/evidence/restore-rto-*.json") || !paths.includes("restore-rto-*.md")) {
      errors.push("evidence upload must include JSON and Markdown restore evidence");
    }
  }
  const reminder = jobs["quarterly-reminder"];
  if (!reminder) {
    errors.push("quarterly-reminder job is missing");
  } else {
    const reminderSteps = Array.isArray(reminder.steps) ? reminder.steps : [];
    if (!reminderSteps.some((step) => String(step?.run ?? "").includes("scripts/check-restore-drill-quarter.sh"))) {
      errors.push("quarterly reminder job must invoke scripts/check-restore-drill-quarter.sh");
    }
    if (reminder.permissions?.issues !== "write") {
      errors.push("quarterly reminder job needs issues: write permission");
    }
  }
  const on = workflow?.on ?? workflow?.[true] ?? {};
  const schedule = Array.isArray(on.schedule) ? on.schedule.map((entry) => entry.cron) : [];
  if (!schedule.includes("30 3 * * 1") || !schedule.includes("0 4 1 1,4,7,10 *")) {
    errors.push("workflow must keep the weekly drill schedule and add the quarterly reminder schedule");
  }
  return errors;
}
