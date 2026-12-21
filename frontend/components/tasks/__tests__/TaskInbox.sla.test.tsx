import { screen } from "@testing-library/react";

import TaskInbox from "../TaskInbox";
import type { TaskDto } from "../../../lib/api";
import { renderWithI18n } from "../../../test-utils/i18n";

const NOW = 1_700_000_000_000;
const mockRefetch = jest.fn();
const mockPush = jest.fn();
const mockSavedViews: never[] = [];
let mockTasks: TaskDto[] = [];

jest.mock("next/navigation", () => ({
  useRouter: () => ({ push: mockPush }),
}));
jest.mock("@tanstack/react-query", () => ({
  useQueryClient: () => ({ invalidateQueries: jest.fn() }),
}));
jest.mock("../../../lib/hooks/useIsMobile", () => ({ useIsMobile: () => false }));
jest.mock("../../../lib/hooks/resources", () => ({
  useTasks: () => ({
    data: mockTasks,
    isLoading: false,
    error: null,
    refetch: mockRefetch,
  }),
  useMyTasks: () => ({ data: mockTasks, isLoading: false, error: null, refetch: mockRefetch }),
}));
jest.mock("../../../lib/tasks/savedViews", () => ({
  addSavedView: jest.fn(),
  removeSavedView: jest.fn(),
  savedViewsSnapshot: () => mockSavedViews,
  savedViewsServerSnapshot: () => mockSavedViews,
  subscribeSavedViews: () => () => undefined,
}));
jest.mock("../../../lib/serverClock", () => ({ serverNow: () => NOW }));
jest.mock("../../ui/overlays", () => ({
  ConfirmDialog: () => null,
  useToast: () => ({ toast: jest.fn() }),
}));
jest.mock("../TaskWorkItem", () => ({
  __esModule: true,
  default: () => <div data-testid="mock-work-item">Work item</div>,
}));

function task(id: string, title: string, overrides: Partial<TaskDto> = {}): TaskDto {
  return {
    id,
    tenantId: "tenant-a",
    workflowInstanceId: "inst-1",
    title,
    description: null,
    assigneeId: "user-1",
    status: "ASSIGNED",
    version: 1,
    decisionComment: null,
    taskType: "GENERIC",
    escalated: false,
    escalateAt: null,
    createdAt: "2026-11-20T09:00:00Z",
    updatedAt: "2026-11-20T09:00:00Z",
    completedAt: null,
    slaSource: null,
    slaTargetMinutes: null,
    ...overrides,
  };
}

describe("TaskInbox SLA countdown", () => {
  beforeEach(() => {
    jest.clearAllMocks();
  });

  it("renders the countdown from the server deadline and the tiered SLA states", () => {
    mockTasks = [
      task("due", "Due task", {
        escalateAt: new Date(NOW + 2 * 60 * 60 * 1000).toISOString(),
        slaSource: "TASK",
        slaTargetMinutes: 180,
      }),
      task("late", "Overdue task", {
        escalateAt: new Date(NOW - 3 * 60 * 60 * 1000).toISOString(),
        slaSource: "APPROVAL",
        slaTargetMinutes: 60,
      }),
      task("none", "No SLA task"),
    ];

    renderWithI18n(<TaskInbox />);

    expect(screen.getByTestId("task-sla-ok")).toHaveTextContent("Due in 2h 0m");
    expect(screen.getByTestId("task-sla-breached")).toHaveTextContent("Overdue by 3h 0m");
    expect(screen.getByTestId("task-sla-breached")).not.toHaveTextContent("-3h");
    expect(screen.getByTestId("task-sla-none")).toHaveTextContent("No SLA");
  });

  it("shows the warning state inside the last hour without going negative", () => {
    mockTasks = [
      task("soon", "Due soon", {
        escalateAt: new Date(NOW + 10 * 60 * 1000).toISOString(),
        slaSource: "MANUAL",
        slaTargetMinutes: 60,
      }),
    ];

    renderWithI18n(<TaskInbox />);

    expect(screen.getByTestId("task-sla-warning")).toHaveTextContent("Due in 10m 0s");
  });
});
