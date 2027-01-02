import { expect, test, type Page, type Route } from "@playwright/test";

/**
 * Failure UX on the task surface (issue 436, T37-N10/N11).
 *
 * A 500 must show a retry and the correlation ID; a 429 on an action must be classified as a
 * rate limit instead of leaking a status code. Both assertions run against mocked responses so
 * the copy and the wiring are deterministic.
 */

const API = "**/api/v1/**";

const task = {
  id: "t-open",
  tenantId: "tenant-a",
  workflowInstanceId: "inst-1",
  title: "Approve travel request",
  description: "Q4 expense report",
  assigneeId: "user-1",
  status: "ASSIGNED",
  version: 1,
  decisionComment: null,
  taskType: "APPROVAL",
  escalated: false,
  escalateAt: new Date(Date.now() + 60 * 60 * 1000).toISOString(),
  createdAt: "2026-11-20T08:00:00Z",
  updatedAt: "2026-11-20T08:00:00Z",
  completedAt: null,
};

function problem(status: number, detail: string): Record<string, unknown> {
  return {
    type: `https://awap.dev/errors/AWAP-${status}`,
    title: "Request failed.",
    status,
    detail,
    code: "AWAP-COMMON-0001",
    timestamp: new Date().toISOString(),
  };
}

async function json(
  route: Route,
  status: number,
  body: unknown,
  headers: Record<string, string> = {},
): Promise<void> {
  await route.fulfill({
    status,
    contentType: "application/json",
    headers,
    body: JSON.stringify(body),
  });
}

async function signIn(page: Page): Promise<void> {
  await page.context().addCookies([
    { name: "awap_session", value: "1", url: "http://localhost:3000" },
    { name: "awap_tenant", value: "tenant-a", url: "http://localhost:3000" },
    { name: "awap_role", value: "MANAGER", url: "http://localhost:3000" },
  ]);
}

test.describe("task failure UX", () => {
  test(
    "a 500 on the inbox shows a retry and never a bare status code",
    { tag: "@negative" },
    async ({ page }) => {
      let listCalls = 0;
      let failing = true;
      await page.route(API, (route) => json(route, 200, []));
      await page.route("**/api/v1/tasks/mine", (route) => json(route, 200, [task]));
      await page.route("**/api/v1/tasks", async (route) => {
        listCalls += 1;
        if (failing) {
          await json(route, 500, problem(500, "Internal error."), {
            // Playwright echoes the caller's origin, which credentialed CORS requires; a wildcard
            // origin would make the browser reject the whole response (no header at all).
            "x-correlation-id": "corr-500",
            "access-control-expose-headers": "x-correlation-id",
          });
          return;
        }
        await json(route, 200, [task]);
      });
      await signIn(page);

      await page.goto("/tasks");

      const errorState = page.getByTestId("error-state");
      // React Query retries a 5xx a few times before surfacing the error state.
      await expect(errorState).toBeVisible({ timeout: 20_000 });
      await expect(errorState).toContainText("The task inbox could not be loaded.");
      // Issue 537: the ID the response carried must reach the DOM. The mock exposes the header the
      // same way the backend does (CORS exposed-header), so this fails if the client drops it.
      await expect(errorState).toContainText("Correlation ID: corr-500");
      // The message itself never leaks the raw status; the ID is the only place a code appears.
      await expect(errorState.locator("span").first()).toHaveText(
        "The task inbox could not be loaded.",
      );

      failing = false;
      const callsBeforeRetry = listCalls;
      await page.getByRole("button", { name: "Retry" }).click();

      await expect.poll(() => listCalls).toBeGreaterThan(callsBeforeRetry);
      await expect(page.getByTestId("task-row-t-open")).toBeVisible();
    },
  );

  test(
    "a 429 on a decision is classified as a rate limit, not a status code",
    { tag: "@negative" },
    async ({ page }) => {
      await page.route(API, (route) => json(route, 200, []));
      await page.route("**/api/v1/tasks/mine", (route) => json(route, 200, [task]));
      await page.route("**/api/v1/tasks", (route) => json(route, 200, [task]));
      await page.route("**/api/v1/tasks/*/*", (route) =>
        json(route, 429, problem(429, "Too many requests."), {
          "x-correlation-id": "corr-429",
          "retry-after": "30",
          "access-control-expose-headers": "x-correlation-id, retry-after",
        }),
      );
      await signIn(page);

      await page.goto("/tasks");
      await page.getByTestId("task-row-t-open").click();
      await page.getByRole("tab", { name: "Decision" }).click();
      await page.getByTestId("task-approve").click();
      await page.getByRole("button", { name: "Confirm" }).click();

      await expect(page.getByTestId("task-error")).toContainText(
        "Too many actions in a row. Wait a moment and try again.",
      );
      // A rate-limited action is where a user most needs the support handle.
      await expect(page.getByTestId("task-error")).toContainText("Correlation ID: corr-429");
      await expect(page.getByTestId("task-error").locator("p")).toHaveText(
        "Too many actions in a row. Wait a moment and try again.",
      );
      await expect(page.getByTestId("toast-viewport")).not.toContainText("Decision recorded");
    },
  );

  test(
    "an invalid CSRF token on a decision shows the forbidden notice and keeps the task open",
    { tag: "@negative" },
    async ({ page }) => {
      await page.route(API, (route) => json(route, 200, []));
      await page.route("**/api/v1/tasks/mine", (route) => json(route, 200, [task]));
      await page.route("**/api/v1/tasks", (route) => json(route, 200, [task]));
      await page.route("**/api/v1/tasks/*/*", (route) =>
        json(route, 403, problem(403, "Invalid CSRF token."), {
          "x-correlation-id": "corr-csrf",
          "access-control-expose-headers": "x-correlation-id",
        }),
      );
      await signIn(page);

      await page.goto("/tasks");
      await page.getByTestId("task-row-t-open").click();
      await page.getByRole("tab", { name: "Decision" }).click();
      await page.getByTestId("task-approve").click();
      await page.getByRole("button", { name: "Confirm" }).click();

      const error = page.getByTestId("task-error");
      await expect(error).toContainText("You are not allowed to act on this task.");
      await expect(error).toContainText("Correlation ID: corr-csrf");
      // The raw status and the server's internal reason never reach the reviewer.
      await expect(error).not.toContainText("403");
      await expect(error).not.toContainText("Invalid CSRF token");
      await expect(page.getByTestId("toast-viewport")).not.toContainText("Decision recorded");
    },
  );
});
