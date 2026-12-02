import { fireEvent, screen } from "@testing-library/react";

import TaskInbox from "../TaskInbox";
import type { TaskDto } from "../../../lib/api";
import { expectNoA11yViolations } from "../../../test-utils/a11y";
import { renderWithI18n } from "../../../test-utils/i18n";

const mockPush = jest.fn();
const mockRefetch = jest.fn();
const mockSavedViews: never[] = [];
let mockTasks: TaskDto[] = [];
let mockLoading = false;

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
    isLoading: mockLoading,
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
jest.mock("../../../lib/serverClock", () => ({ serverNow: () => 1_700_000_000_000 }));
jest.mock("../../ui/overlays", () => ({
  ConfirmDialog: () => null,
  useToast: () => ({ toast: jest.fn() }),
}));
jest.mock("../TaskWorkItem", () => {
  const React = jest.requireActual("react");
  return {
    __esModule: true,
    default: React.forwardRef(function MockWorkItem(_props: unknown, ref: unknown) {
      React.useImperativeHandle(ref, () => ({
        focus: jest.fn(),
        requestDecision: jest.fn(),
      }));
      return <div data-testid="mock-work-item">Work item</div>;
    }),
  };
});

function task(id: string, title: string): TaskDto {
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
    taskType: "APPROVAL",
    escalated: false,
    escalateAt: "2026-11-20T13:00:00Z",
    createdAt: "2026-11-20T09:00:00Z",
    updatedAt: "2026-11-20T09:00:00Z",
    completedAt: null,
  };
}

describe("TaskInbox", () => {
  beforeEach(() => {
    jest.clearAllMocks();
    mockTasks = [task("task-1", "Approve leave request")];
    mockLoading = false;
  });

  it("renders the list, filters and a selected work item", () => {
    renderWithI18n(<TaskInbox />);

    expect(screen.getByTestId("task-list")).toBeInTheDocument();
    expect(screen.getByTestId("task-filters")).toBeInTheDocument();

    fireEvent.click(screen.getByTestId("task-row-task-1"));
    expect(screen.getByTestId("mock-work-item")).toBeInTheDocument();
  });

  it("renders an actionable empty state", () => {
    mockTasks = [];
    renderWithI18n(<TaskInbox />);
    expect(screen.getByTestId("task-list-empty")).toBeInTheDocument();
  });

  it("renders the loading state without crashing", () => {
    mockLoading = true;
    renderWithI18n(<TaskInbox />);
    expect(screen.getByTestId("task-inbox")).toBeInTheDocument();
    expect(screen.queryByTestId("task-list")).not.toBeInTheDocument();
  });

  it("has no accessibility violations", async () => {
    const { container } = renderWithI18n(<TaskInbox />);
    await expectNoA11yViolations(container);
  });
});
