import type { Project } from "@playwright/test";

/**
 * Browser projects for the Playwright suite (issue 541).
 *
 * PR runs stay Chromium-only because that is the fast, deterministic shape; Firefox and WebKit are
 * opt-in through `E2E_BROWSERS` and are exercised by the nightly `@negative` matrix. An unknown value
 * fails fast instead of silently falling back, because a typo would otherwise turn the matrix into a
 * second Chromium run that proves nothing.
 */
export const BROWSER_NAMES = ["chromium", "firefox", "webkit"] as const;

export type BrowserName = (typeof BROWSER_NAMES)[number];

export const DEFAULT_BROWSERS: readonly BrowserName[] = ["chromium"];

/** The device profile per engine, supplied by `playwright.config.ts` so this module stays pure. */
export type DeviceProfiles = Record<BrowserName, Project["use"]>;

export class UnknownBrowserError extends Error {
  constructor(readonly value: string) {
    super(
      `Unsupported E2E_BROWSERS value "${value}". Use a comma-separated subset of ${BROWSER_NAMES.join(
        ", ",
      )} (for example E2E_BROWSERS=firefox,webkit).`,
    );
    this.name = "UnknownBrowserError";
  }
}

/**
 * Parses `E2E_BROWSERS` into an ordered, de-duplicated, validated list.
 *
 * An empty or missing value means the PR default; anything unrecognised throws so a broken matrix
 * cannot look green.
 */
export function parseBrowsers(raw: string | undefined): BrowserName[] {
  const value = (raw ?? "").trim();
  if (value === "") {
    return [...DEFAULT_BROWSERS];
  }
  const names: BrowserName[] = [];
  for (const part of value.split(",")) {
    const name = part.trim().toLowerCase();
    if (name === "") {
      continue;
    }
    if (!(BROWSER_NAMES as readonly string[]).includes(name)) {
      throw new UnknownBrowserError(part.trim());
    }
    if (!names.includes(name as BrowserName)) {
      names.push(name as BrowserName);
    }
  }
  if (names.length === 0) {
    throw new UnknownBrowserError(value);
  }
  return names;
}

/** One Playwright project per requested engine, in the order the caller asked for. */
export function browserProjects(raw: string | undefined, devices: DeviceProfiles): Project[] {
  return parseBrowsers(raw).map((name) => ({
    name,
    use: { ...devices[name] },
  }));
}
