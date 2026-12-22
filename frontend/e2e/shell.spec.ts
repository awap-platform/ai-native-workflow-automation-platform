import { expect, test } from "@playwright/test";

import { flattenNavItems } from "../lib/navigation";
import { installApiMocks, setSession } from "./a11yFixtures";

/**
 * App Shell and keyboard guarantees (UI/UX phase 1, T1-05 / T1-06 / T1-07 and
 * U1-01 / U1-02 / U1-07).
 */
test.describe.configure({ timeout: 120_000 });

const HEADINGS: Record<string, string> = {
  "/tasks": "Task inbox",
  "/workflows": "Workflows",
  "/workflows/designer": "Workflow Designer",
  "/forms/builder": "Form Builder",
  "/forms/fill": "Fill Form",
  "/instances": "Workflow Instances",
  "/documents": "Documents",
  "/analytics": "Analytics",
  "/notifications": "Notifications",
  "/notification-templates": "Notification templates",
  "/organizations": "Organizations",
  "/copilot": "AI Copilot",
  "/admin": "Identity console",
  "/admin/operate": "Operate console",
  "/admin/audit": "Audit log",
  "/admin/csp": "CSP reports",
  "/admin/sso": "Single sign-on providers",
  "/admin/incidents": "Incidents",
  "/design-system": "Design system",
};

test("every sidebar destination returns 200 and renders its heading", async ({ page }) => {
  await setSession(page, { tenant: "tenant-a", role: "TENANT_ADMIN" });
  await installApiMocks(page, false);

  for (const item of flattenNavItems()) {
    const response = await page.goto(item.href);
    expect(response?.status(), `${item.href} status`).toBe(200);
    const heading = HEADINGS[item.href];
    if (!heading) {
      throw new Error(`Missing heading map for ${item.href}`);
    }
    await expect(
      page.getByRole("heading", { name: heading, exact: true }),
    ).toBeVisible({ timeout: 30_000 });
  }
});

test("mobile drawer closes with Escape and returns focus to the trigger", async ({ page }) => {
  await page.setViewportSize({ width: 360, height: 800 });
  await setSession(page, { tenant: "tenant-a", role: "TENANT_ADMIN" });
  await installApiMocks(page, false);
  await page.goto("/dashboard");
  await expect(page.getByRole("heading", { name: "Dashboard" })).toBeVisible();

  const trigger = page.getByTestId("open-mobile-menu");
  await trigger.click();
  const drawer = page.getByTestId("mobile-drawer");
  await expect(drawer).toBeVisible();
  await expect(drawer.getByRole("link", { name: "Inbox" })).toBeVisible();

  await page.keyboard.press("Escape");
  await expect(drawer).toBeHidden();
  await expect(trigger).toBeFocused();
});

test("Ctrl+K opens a command palette with at least 10 results and Enter navigates", async ({
  page,
}) => {
  await setSession(page, { tenant: "tenant-a", role: "TENANT_ADMIN" });
  await installApiMocks(page, false);
  await page.goto("/dashboard");
  await expect(page.getByRole("heading", { name: "Dashboard" })).toBeVisible();

  await page.keyboard.press("Control+K");
  const palette = page.getByTestId("command-palette");
  await expect(palette).toBeVisible();
  expect(await page.getByRole("option").count()).toBeGreaterThanOrEqual(10);

  await page.keyboard.press("Enter");
  await expect(page).toHaveURL(/\/tasks$/);
});

test("a non-admin role hides admin destinations and blocks the admin URL", async ({ page }) => {
  await setSession(page, { tenant: "tenant-a", role: "EMPLOYEE" });
  await installApiMocks(page, false);
  await page.goto("/dashboard");
  await expect(page.getByRole("heading", { name: "Dashboard" })).toBeVisible();
  await expect(page.getByRole("link", { name: "CSP reports" })).toHaveCount(0);
  await expect(page.getByRole("link", { name: "Design system" })).toHaveCount(0);

  await page.goto("/admin/csp");
  await expect(page.getByTestId("forbidden-state")).toBeVisible();
  await expect(page.getByTestId("forbidden-state")).toContainText(
    "You do not have permission to view this.",
  );
});

test("a missing role cookie fails closed instead of exposing admin navigation", async ({ page }) => {
  await setSession(page, { tenant: "tenant-a", role: null });
  await installApiMocks(page, false);
  await page.goto("/dashboard");
  await expect(page.getByRole("heading", { name: "Dashboard" })).toBeVisible();

  await expect(page.getByRole("link", { name: "CSP reports" })).toHaveCount(0);
  await expect(page.getByRole("link", { name: "Identity console" })).toHaveCount(0);
  await expect(page.getByTestId("role-unavailable")).toBeVisible();
  await expect(page.getByTestId("topbar-role-unavailable")).toBeVisible();

  await page.goto("/admin/csp");
  await expect(page.getByTestId("forbidden-state")).toBeVisible();
});

test("admin navigation returns when the role cookie is restored", async ({ page }) => {
  await setSession(page, { tenant: "tenant-a", role: "TENANT_ADMIN" });
  await installApiMocks(page, false);
  await page.goto("/dashboard");
  await expect(page.getByRole("heading", { name: "Dashboard" })).toBeVisible();

  await expect(page.getByRole("link", { name: "CSP reports" })).toBeVisible();
  await expect(page.getByTestId("role-unavailable")).toHaveCount(0);
});

test("an unknown route renders the 404 screen with a way back", async ({ page }) => {
  await page.goto("/this-route-does-not-exist");
  await expect(page.getByRole("heading", { name: "Page not found" })).toBeVisible();
  await expect(page.getByRole("link", { name: "Go to the dashboard" })).toHaveAttribute(
    "href",
    "/dashboard",
  );
});

/**
 * JS-disabled fallback (UI/UX phase 10). The server-rendered `<noscript>` notice
 * in the root layout must explain the requirement instead of showing a blank
 * page.
 */
test.describe("fallbacks with JavaScript disabled", () => {
  test.use({ javaScriptEnabled: false });

  test("the noscript notice explains that JavaScript is required", async ({ page }) => {
    await page.goto("/");
    await expect(page.getByText(/This application needs JavaScript/)).toBeVisible();
    await expect(page.locator("noscript")).toHaveCount(1);
  });
});

test("the in-app tour appears on the dashboard and the dismissal persists", async ({ page }) => {
  await setSession(page, { tenant: "tenant-a", role: "TENANT_ADMIN" });
  await installApiMocks(page, false);
  await page.goto("/dashboard");
  await expect(page.getByRole("heading", { name: "Dashboard" })).toBeVisible();

  await page.evaluate(() => window.localStorage.clear());
  await page.reload();
  const tour = page.getByTestId("in-app-tour");
  await expect(tour).toBeVisible();
  await expect(tour.getByRole("heading", { name: "Getting started" })).toBeVisible();

  await page.getByTestId("dismiss-tour").click();
  await expect(tour).toHaveCount(0);

  await page.reload();
  await expect(page.getByRole("heading", { name: "Dashboard" })).toBeVisible();
  await expect(page.getByTestId("in-app-tour")).toHaveCount(0);
});

test("keyboard-only: Tab reaches the sidebar and Enter navigates", async ({ page }) => {
  await setSession(page, { tenant: "tenant-a", role: "TENANT_ADMIN" });
  await installApiMocks(page, false);
  await page.goto("/dashboard");
  await expect(page.getByRole("heading", { name: "Dashboard" })).toBeVisible();

  let inboxReached = false;
  for (let attempt = 0; attempt < 60; attempt += 1) {
    await page.keyboard.press("Tab");
    const active = await page.evaluate(() => {
      const element = document.activeElement as HTMLElement | null;
      return {
        tag: element?.tagName ?? "",
        text: element?.textContent?.trim() ?? "",
      };
    });
    if (active.tag === "A" && active.text === "Inbox") {
      inboxReached = true;
      break;
    }
  }
  expect(inboxReached, "the sidebar Inbox link must be reachable with Tab").toBe(true);
  await page.keyboard.press("Enter");
  await expect(page).toHaveURL(/\/tasks$/);
  await expect(page.getByRole("heading", { name: "Task inbox" })).toBeVisible();
});

test("the shell does not scroll horizontally at 320px", async ({ page }) => {
  await page.setViewportSize({ width: 320, height: 640 });
  await setSession(page, { tenant: "tenant-a", role: "TENANT_ADMIN" });
  await installApiMocks(page, false);
  await page.goto("/dashboard");
  await expect(page.getByRole("heading", { name: "Dashboard" })).toBeVisible();

  const dimensions = await page.evaluate(() => ({
    scrollWidth: document.documentElement.scrollWidth,
    clientWidth: document.documentElement.clientWidth,
  }));
  expect(dimensions.scrollWidth).toBeLessThanOrEqual(dimensions.clientWidth + 1);
});

test("the shell LCP stays below 2.5s on the production stack", async ({ page }) => {
  test.skip(process.env.E2E_EXTERNAL_STACK !== "1", "LCP is measured against the production stack");
  await setSession(page, { tenant: "tenant-a", role: "TENANT_ADMIN" });
  await installApiMocks(page, false);
  await page.goto("/dashboard");
  await expect(page.getByRole("heading", { name: "Dashboard" })).toBeVisible();

  const lcp = await page.evaluate(
    () =>
      new Promise<number>((resolve) => {
        let value = 0;
        const observer = new PerformanceObserver((list) => {
          const entries = list.getEntries();
          const last = entries[entries.length - 1];
          if (last) {
            value = last.startTime;
          }
        });
        observer.observe({ type: "largest-contentful-paint", buffered: true });
        window.setTimeout(() => {
          observer.disconnect();
          resolve(value);
        }, 1000);
      }),
  );
  expect(lcp).toBeGreaterThan(0);
  expect(lcp).toBeLessThan(2500);
});
