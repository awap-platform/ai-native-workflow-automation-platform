import { expect, test, type Page, type Route } from "@playwright/test";

/**
 * Object-level authorization on the task surface (issue 436, T37-N04..N06).
 *
 * The suite already proves the backend returns 403 for a foreign task; these specs prove the SPA
 * turns that into a visible "not authorised" state instead of a broken page or action buttons.
 */

const API = "**/api/v1/**";

interface TaskDto {
  id: string;
  tenantId: string;
  workflowInstanceId: string | null;
  title: string;
  description: string | null;
  assigneeId: string | null;
  status: string;
  version: number;
  decisionComment: string | null;
  taskType: string;
  escalated: boolean;
  escalateAt: string | null;
  createdAt: string;
  updatedAt: string;
  completedAt: string | null;
}

const NOW = Date.now();

function task(overrides: Partial<TaskDto> & { id: string; title: string }): TaskDto {
  return {
    tenantId: "tenant-a",
    workflowInstanceId: "inst-1",
    description: "Q4 expense report",
    assigneeId: "user-a",
    status: "ASSIGNED",
    version: 1,
    decisionComment: null,
    taskType: "APPROVAL",
    escalated: false,
    escalateAt: new Date(NOW + 60 * 60 * 1000).toISOString(),
    createdAt: "2026-11-20T08:00:00Z",
    updatedAt: "2026-11-20T08:00:00Z",
    completedAt: null,
    ...overrides,
  };
}

const foreignTask = task({ id: "t-foreign", title: "Approve board resolution" });
const ownTask = task({ id: "t-own", title: "Approve my expense", assigneeId: "user-b" });

function problem(status: number, detail: string): Record<string, unknown> {
  return {
    type: `https://awap.dev/errors/AWAP-${status}`,
    title: "Request failed.",
    status,
    detail,
    code: "AWAP-COMMON-0005",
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

async function signIn(page: Page, role: string): Promise<void> {
  await page.context().addCookies([
    { name: "awap_session", value: "1", url: "http://localhost:3000" },
    { name: "awap_tenant", value: "tenant-a", url: "http://localhost:3000" },
    { name: "awap_role", value: role, url: "http://localhost:3000" },
  ]);
}

/** Shell reads (health, notifications, tenants) that are irrelevant to the assertion. */
async function mockShell(page: Page): Promise<void> {
  await page.route(API, (route) => json(route, 200, []));
}

test.describe("task authorization", () => {
  test(
    "a tenant-scope denial renders the forbidden state with no action buttons",
    { tag: "@negative" },
    async ({ page }) => {
      await mockShell(page);
      await page.route("**/api/v1/tasks/mine", (route) =>
        json(route, 403, problem(403, "Access is denied."), { "x-correlation-id": "corr-403" }),
      );
      await page.route("**/api/v1/tasks", (route) =>
        json(route, 403, problem(403, "Access is denied."), { "x-correlation-id": "corr-403" }),
      );
      await signIn(page, "EMPLOYEE");

      await page.goto("/tasks");

      await expect(page.getByTestId("forbidden-state")).toBeVisible();
      await expect(page.getByTestId("task-approve")).toHaveCount(0);
      await expect(page.getByTestId("task-row-t-foreign")).toHaveCount(0);
    },
  );

  test(
    "an employee only sees their own work items, never the tenant-wide list",
    { tag: "@negative" },
    async ({ page }) => {
      await mockShell(page);
      // The tenant-scoped API returns only the caller's rows for an employee; the tenant-wide
      // list is never exposed to this role.
      await page.route("**/api/v1/tasks/mine", (route) => json(route, 200, [ownTask]));
      await page.route("**/api/v1/tasks", (route) => json(route, 200, [ownTask]));
      await signIn(page, "EMPLOYEE");

      await page.goto("/tasks");

      await expect(page.getByTestId("task-row-t-own")).toBeVisible();
      await expect(page.getByTestId("task-row-t-foreign")).toHaveCount(0);
      await expect(page.getByTestId("task-result-count")).toHaveText("1 result");
    },
  );

  test(
    "acting on another user's task surfaces the refusal and leaves the task unchanged",
    { tag: "@negative" },
    async ({ page }) => {
      await mockShell(page);
      await page.route("**/api/v1/tasks/mine", (route) => json(route, 200, [foreignTask]));
      await page.route("**/api/v1/tasks", (route) => json(route, 200, [foreignTask]));
      await page.route("**/api/v1/tasks/*/*", (route) =>
        json(route, 403, problem(403, "The task is assigned to another user."), {
          "x-correlation-id": "corr-foreign",
        }),
      );
      await signIn(page, "MANAGER");

      await page.goto("/tasks");
      await page.getByTestId("task-row-t-foreign").click();
      await page.getByRole("tab", { name: "Decision" }).click();
      await page.getByTestId("task-approve").click();
      await page.getByRole("button", { name: "Confirm" }).click();

      await expect(page.getByTestId("task-error")).toContainText(
        "You are not allowed to act on this task.",
      );
      await expect(page.getByRole("dialog")).toHaveCount(0);
      await expect(page.getByTestId("toast-viewport")).not.toContainText("Decision recorded");
      await expect(page.getByTestId("task-row-t-foreign")).toContainText("Assigned");
    },
  );
});
