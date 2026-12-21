/**
 * Read-only helpers for the optional process SLA policy declared in a workflow definition
 * (issue 624). The designer never edits the policy; it preserves the raw node on save and renders
 * a human-readable summary.
 */
export interface ProcessSlaPolicy {
  targetSeconds: number;
  warningOffsetsSeconds: number[];
}

function isRecord(value: unknown): value is Record<string, unknown> {
  return typeof value === "object" && value !== null && !Array.isArray(value);
}

function positiveInteger(value: unknown): number | null {
  return typeof value === "number" && Number.isInteger(value) && value > 0 ? value : null;
}

function targetFrom(seconds: unknown, minutes: unknown): number | null {
  const fromSeconds = positiveInteger(seconds);
  if (fromSeconds !== null) {
    return fromSeconds;
  }
  const fromMinutes = positiveInteger(minutes);
  return fromMinutes === null ? null : fromMinutes * 60;
}

function offsetsFrom(seconds: unknown, minutes: unknown): number[] | null {
  const source = Array.isArray(seconds) ? seconds : Array.isArray(minutes) ? minutes : null;
  if (source === null) {
    if (seconds !== undefined || minutes !== undefined) {
      return null;
    }
    return [];
  }
  const multiplier = Array.isArray(seconds) ? 1 : 60;
  const offsets: number[] = [];
  for (const entry of source) {
    const value = positiveInteger(entry);
    if (value === null) {
      return null;
    }
    offsets.push(value * multiplier);
  }
  return offsets;
}

/** Lenient reader for the summary: malformed or absent nodes yield null. */
export function parseProcessSla(definitionJson: string): ProcessSlaPolicy | null {
  let parsed: unknown;
  try {
    parsed = JSON.parse(definitionJson);
  } catch {
    return null;
  }
  if (!isRecord(parsed) || !isRecord(parsed.processSla)) {
    return null;
  }
  const node = parsed.processSla;
  const targetSeconds = targetFrom(node.targetSeconds, node.targetMinutes);
  if (targetSeconds === null) {
    return null;
  }
  const warningOffsetsSeconds = offsetsFrom(
    node.warningOffsetsSeconds,
    node.warningOffsetsMinutes,
  );
  if (warningOffsetsSeconds === null) {
    return null;
  }
  return { targetSeconds, warningOffsetsSeconds };
}

/** Raw `processSla` node for a lossless round trip through the designer save. */
export function rawProcessSla(definitionJson: string): unknown {
  try {
    const parsed: unknown = JSON.parse(definitionJson);
    return isRecord(parsed) ? parsed.processSla : undefined;
  } catch {
    return undefined;
  }
}

/** Compact duration label such as `1h 30m`, `15m` or `45s`. */
export function formatSlaDuration(totalSeconds: number): string {
  const safe = Math.max(0, Math.floor(totalSeconds));
  const hours = Math.floor(safe / 3600);
  const minutes = Math.floor((safe % 3600) / 60);
  const seconds = safe % 60;
  const parts: string[] = [];
  if (hours > 0) {
    parts.push(`${hours}h`);
  }
  if (minutes > 0) {
    parts.push(`${minutes}m`);
  }
  if (seconds > 0 || parts.length === 0) {
    parts.push(`${seconds}s`);
  }
  return parts.join(" ");
}

/** Summary line for the configured warning offsets, e.g. `15m, 30m before the deadline`. */
export function formatWarningOffsets(offsets: number[]): string {
  if (offsets.length === 0) {
    return "No warnings configured.";
  }
  return `Warnings: ${offsets.map(formatSlaDuration).join(", ")} before the deadline.`;
}
