// Shared query-expectation classification for the live Prometheus dashboard check (issue #660).

export function evaluateQueryExpectation({ expected, count, label, expr }) {
  const ok = expected === "empty" ? count === 0 : count > 0;
  const detail = count === 0
    ? `${label}: query returned no series for: ${expr}`
    : `${label}: ${count} series`;
  return { ok, detail };
}

export function failedChecksSummary(checks) {
  const failed = checks.filter((check) => !check.ok);
  if (failed.length === 0) {
    return "";
  }
  return [
    `${failed.length} check(s) failed:`,
    ...failed.map((check) => `  - ${check.name}: ${check.detail}`),
  ].join("\n");
}
