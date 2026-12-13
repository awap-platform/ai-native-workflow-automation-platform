import {
  BROWSER_NAMES,
  DEFAULT_BROWSERS,
  UnknownBrowserError,
  browserProjects,
  parseBrowsers,
  type DeviceProfiles,
} from "../e2eBrowsers";

/**
 * Issue 541: the nightly matrix is only meaningful while the browser selection is explicit.
 * A typo must fail fast (not silently run Chromium twice) and an empty value must keep the PR run
 * Chromium-only.
 */
describe("parseBrowsers", () => {
  it("defaults to Chromium when nothing is configured", () => {
    expect(parseBrowsers(undefined)).toEqual(["chromium"]);
    expect(parseBrowsers("")).toEqual(["chromium"]);
    expect(parseBrowsers("   ")).toEqual(["chromium"]);
    expect([...DEFAULT_BROWSERS]).toEqual(["chromium"]);
  });

  it("accepts a single engine, trimmed and case-insensitive", () => {
    expect(parseBrowsers("firefox")).toEqual(["firefox"]);
    expect(parseBrowsers("  WebKit ")).toEqual(["webkit"]);
  });

  it("keeps the requested order, trims entries and drops duplicates", () => {
    expect(parseBrowsers("webkit, chromium ,webkit")).toEqual(["webkit", "chromium"]);
    expect(parseBrowsers("chromium,,firefox,")).toEqual(["chromium", "firefox"]);
  });

  it("knows exactly the three engines the nightly matrix runs", () => {
    expect([...BROWSER_NAMES]).toEqual(["chromium", "firefox", "webkit"]);
    expect(parseBrowsers(BROWSER_NAMES.join(","))).toEqual([...BROWSER_NAMES]);
  });

  it("fails fast on an unknown engine instead of falling back to Chromium", () => {
    expect(() => parseBrowsers("safari")).toThrow(UnknownBrowserError);
    expect(() => parseBrowsers("chromium,edge")).toThrow(/Unsupported E2E_BROWSERS value "edge"/);
    // A value made only of separators is invalid, not "empty".
    expect(() => parseBrowsers(",,")).toThrow(UnknownBrowserError);
  });

  it("names the valid options in the error so the message is actionable", () => {
    try {
      parseBrowsers("netscape");
      throw new Error("expected parseBrowsers to throw");
    } catch (error) {
      expect(error).toBeInstanceOf(UnknownBrowserError);
      expect((error as UnknownBrowserError).value).toBe("netscape");
      expect((error as Error).message).toContain("chromium, firefox, webkit");
      expect((error as Error).name).toBe("UnknownBrowserError");
    }
  });
});

const DEVICES = {
  chromium: { browserName: "chromium" },
  firefox: { browserName: "firefox" },
  webkit: { browserName: "webkit" },
} as unknown as DeviceProfiles;

describe("browserProjects", () => {
  it("builds one project per engine with the matching device profile", () => {
    const projects = browserProjects("chromium,firefox,webkit", DEVICES);

    expect(projects.map((project) => project.name)).toEqual(["chromium", "firefox", "webkit"]);
    expect(projects[0]?.use).toEqual({ browserName: "chromium" });
    expect(projects[1]?.use).toEqual({ browserName: "firefox" });
    expect(projects[2]?.use).toEqual({ browserName: "webkit" });
  });

  it("returns a single project for the PR default", () => {
    expect(browserProjects(undefined, DEVICES).map((project) => project.name)).toEqual([
      "chromium",
    ]);
  });

  it("copies the device profile instead of sharing it", () => {
    const projects = browserProjects("chromium", DEVICES);
    expect(projects[0]?.use).not.toBe(DEVICES.chromium);
    expect(DEVICES.chromium).toEqual({ browserName: "chromium" });
  });

  it("propagates an unknown engine", () => {
    expect(() => browserProjects("opera", DEVICES)).toThrow(UnknownBrowserError);
  });
});
