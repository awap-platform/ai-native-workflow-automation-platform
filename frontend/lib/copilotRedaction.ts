/**
 * Tool-argument redaction for the Copilot UI (issue 548, WP-13).
 *
 * Split out of `lib/copilot.ts` so the shared helpers stay under the file-size budget. Sensitive
 * argument keys are replaced as a whole and PII inside string values is masked before the UI
 * renders tool arguments.
 */

const SENSITIVE_KEY = /pass(word)?|secret|token|authorization|api[-_]?key|card|iban|email|phone|ssn/i;
const EMAIL = /\b[\w.+-]+@[\w-]+\.[\w.-]+\b/g;
const IBAN = /\b[A-Z]{2}\d{2}[A-Z0-9]{10,30}\b/g;
const CARD = /\b(?:\d[ -]?){13,19}\b/g;
const PHONE = /\b(?:\+?\d[\d\s().-]{7,}\d)\b/g;
const REDACTED = "[REDACTED]";
const PII_REDACTED = "[PII_REDACTED]";

/** Redacts sensitive argument keys and PII values before the UI renders tool arguments. */
export function redactArguments(value: unknown, depth = 0): unknown {
  if (depth > 4) {
    return "[TRUNCATED]";
  }
  if (typeof value === "string") {
    return redactString(value);
  }
  if (Array.isArray(value)) {
    return value.slice(0, 20).map((entry) => redactArguments(entry, depth + 1));
  }
  if (value && typeof value === "object") {
    const entries = Object.entries(value as Record<string, unknown>).slice(0, 30);
    return Object.fromEntries(
      entries.map(([key, entry]) => [
        key,
        SENSITIVE_KEY.test(key) ? REDACTED : redactArguments(entry, depth + 1),
      ]),
    );
  }
  return value;
}

function redactString(value: string): string {
  return value
    .replace(EMAIL, PII_REDACTED)
    .replace(IBAN, PII_REDACTED)
    .replace(CARD, PII_REDACTED)
    .replace(PHONE, PII_REDACTED);
}
