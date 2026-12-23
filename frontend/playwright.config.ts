import { defineConfig, devices } from "@playwright/test";

import { browserProjects, type DeviceProfiles } from "./lib/e2eBrowsers";

const externalStack = process.env.E2E_EXTERNAL_STACK === "1";
// The live product journey (issue #158) needs the Compose backend, seeded tenant and Kafka.
// Keep it out of the dependency-free PR run unless the stack explicitly enabled it.
const liveStack = process.env.E2E_LIVE_STACK === "1";
// Issue #284: the nightly live-provider variant is opt-in; PR CI runs the deterministic journey.
const liveProvider = process.env.E2E_AI_LIVE_PROVIDER === "1";

const DEVICES: DeviceProfiles = {
  chromium: devices["Desktop Chrome"],
  firefox: devices["Desktop Firefox"],
  webkit: devices["Desktop Safari"],
};

const testIgnore = [
  ...(liveStack
    ? []
    : [
        "**/live-journey.spec.ts",
        "**/document-scan-real.spec.ts",
        "**/combined-automation-live.spec.ts",
        "**/copilot-journey.spec.ts",
        "**/copilot-live-provider.spec.ts",
        // Issue 540: the cross-tenant journeys need the real stack and the seeded identities.
        "**/authorization-live.spec.ts",
        // Issue 623: the SSO live journey needs the Compose backend and the stub IdP.
        "**/sso-live.spec.ts",
        // Issue 635: notification configuration and chat delivery wiring need the Compose stack.
        "**/notifications-live.spec.ts",
      ]),
  ...(liveProvider ? [] : ["**/copilot-live-provider.spec.ts"]),
];

export default defineConfig({
  testDir: "./e2e",
  ...(testIgnore.length > 0 ? { testIgnore } : {}),
  fullyParallel: false,
  // One worker keeps the seeded fixtures deterministic; shard only once the suite is stable.
  workers: 1,
  retries: process.env.CI ? 1 : 0,
  globalSetup: "./e2e/global-setup.ts",
  reporter: process.env.CI ? [["list"], ["html", { open: "never" }]] : "list",
  ...(externalStack
    ? {}
    : {
        webServer: {
          command: "pnpm dev",
          url: "http://localhost:3000",
          reuseExistingServer: !process.env.CI,
        },
      }),
  use: {
    baseURL: process.env.E2E_BASE_URL ?? "http://localhost:3000",
    trace: "retain-on-failure",
    screenshot: "only-on-failure",
    video: "retain-on-failure",
  },
  // Issue 541: Chromium on PRs, Firefox and WebKit opt-in through E2E_BROWSERS. An unknown value
  // throws here (module load) so the job fails immediately instead of running the wrong engine.
  projects: browserProjects(process.env.E2E_BROWSERS, DEVICES),
});
