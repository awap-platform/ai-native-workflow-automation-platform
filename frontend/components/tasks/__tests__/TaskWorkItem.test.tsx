import { fireEvent, render, screen, waitFor, within } from "@testing-library/react";
import { ApiError, type TaskActivityDto, type TaskDto } from "../../../lib/api";
import { clearDraft, loadDraft } from "../../../lib/tasks/drafts";
import { ToastProvider } from "../../ui/overlays";
import TaskWorkItem from "../TaskWorkItem";

const mutateAsync = jest.fn();
const reset = jest.fn();
const deleteCommentMutate = jest.fn();
const addCommentMutate = jest.fn();
let mockActivity: TaskActivityDto[] = [];

jest.mock("../../../lib/hooks/resources", () => ({
  useTaskAction: () => ({ mutateAsync, isPending: false, reset }),
  useTaskActivity: () => ({ data: mockActivity, isLoading: false }),
  useTaskAttachments: () => ({ data: [], isLoading: false }),
  useAddTaskComment: () => ({ mutate: addCommentMutate, isPending: false }),
  useAttachTaskFile: () => ({ mutate: jest.fn(), isPending: false }),
  useDeleteTaskComment: () => ({ mutate: deleteCommentMutate, isPending: false }),
}));

const NOW = Date.parse("2026-11-20T12:00:00Z");

function task(overrides: Partial<TaskDto> = {}): TaskDto {
  return {
    id: "task-1",
    tenantId: "tenant-a",
    workflowInstanceId: "inst-1",
    title: "Approve expense",
    description: "Q4 report",
    assigneeId: "user-1",
    status: "ASSIGNED",
    version: 3,
    decisionComment: null,
    taskType: "APPROVAL",
    escalated: false,
    escalateAt: "2026-11-20T13:00:00Z",
    createdAt: "2026-11-20T09:00:00Z",
    updatedAt: "2026-11-20T09:30:00Z",
    completedAt: null,
    ...overrides,
  };
}

function renderItem(overrides: Partial<TaskDto> = {}, onReload = jest.fn()) {
  return render(
    <ToastProvider>
      <TaskWorkItem task={task(overrides)} now={NOW} onReload={onReload} />
    </ToastProvider>,
  );
}

beforeEach(() => {
  jest.resetAllMocks();
  mockActivity = [];
  window.localStorage.clear();
  clearDraft("task-1");
});

describe("TaskWorkItem decisions", () => {
  it("requires a comment before rejecting and refuses to open the confirmation", () => {
    renderItem();
    fireEvent.click(screen.getByRole("tab", { name: "Decision" }));
    fireEvent.click(screen.getByTestId("task-reject"));

    expect(screen.getByTestId("task-error")).toHaveTextContent(
      "A comment is required to reject a work item.",
    );
    expect(screen.queryByTestId("confirm-dialog")).not.toBeInTheDocument();
    expect(mutateAsync).not.toHaveBeenCalled();
  });

  it("approves once even when the confirm button is double-clicked", async () => {
    mutateAsync.mockImplementation(() => new Promise(() => undefined));
    renderItem();

    fireEvent.click(screen.getByRole("tab", { name: "Decision" }));
    fireEvent.click(screen.getByTestId("task-approve"));
    const confirm = screen.getByRole("button", { name: "Confirm" });

    fireEvent.click(confirm);
    fireEvent.click(confirm);

    expect(mutateAsync).toHaveBeenCalledTimes(1);
    expect(mutateAsync).toHaveBeenCalledWith(
      expect.objectContaining({ id: "task-1", action: "approve" }),
    );
  });

  it("sends the rejection comment and clears the draft on success", async () => {
    mutateAsync.mockResolvedValue(task({ status: "REJECTED" }));
    renderItem();

    fireEvent.click(screen.getByRole("tab", { name: "Decision" }));
    fireEvent.change(screen.getByTestId("task-comment"), {
      target: { value: "Missing receipt" },
    });
    expect(loadDraft("task-1")).toBe("Missing receipt");

    fireEvent.click(screen.getByTestId("task-reject"));
    fireEvent.click(screen.getByRole("button", { name: "Confirm" }));

    await waitFor(() =>
      expect(mutateAsync).toHaveBeenCalledWith({
        id: "task-1",
        action: "reject",
        comment: "Missing receipt",
      }),
    );
    await waitFor(() => expect(loadDraft("task-1")).toBe(""));
  });

  it("translates a 409 into a human conflict message and offers a reload", async () => {
    const onReload = jest.fn();
    mutateAsync.mockRejectedValue(new ApiError(409, "conflict", "corr-9"));
    renderItem({ status: "IN_PROGRESS" }, onReload);

    fireEvent.click(screen.getByRole("tab", { name: "Decision" }));
    fireEvent.click(screen.getByTestId("task-approve"));
    fireEvent.click(screen.getByRole("button", { name: "Confirm" }));

    const alert = await screen.findByTestId("task-error");
    expect(alert).toHaveTextContent(
      "This work item changed while you were reading it. Reload and try again.",
    );
    expect(alert).toHaveTextContent("Correlation ID: corr-9");
    fireEvent.click(screen.getByRole("button", { name: "Reload the work item" }));
    expect(onReload).toHaveBeenCalledTimes(1);
  });

  it("shows no correlation line when the failure carried none", async () => {
    mutateAsync.mockRejectedValue(new ApiError(500, "boom"));
    renderItem({ status: "IN_PROGRESS" });

    fireEvent.click(screen.getByRole("tab", { name: "Decision" }));
    fireEvent.click(screen.getByTestId("task-approve"));
    fireEvent.click(screen.getByRole("button", { name: "Confirm" }));

    const alert = await screen.findByTestId("task-error");
    expect(alert).not.toHaveTextContent("Correlation ID:");
  });

  it("shows the recorded timeline and the contract variables", () => {
    renderItem({ status: "REJECTED", completedAt: "2026-11-20T10:00:00Z", decisionComment: "No" });

    fireEvent.click(screen.getByRole("tab", { name: "History" }));
    const history = within(screen.getByLabelText("Recorded history"));
    expect(history.getByText("Rejected")).toBeInTheDocument();
    expect(history.getByText("No")).toBeInTheDocument();

    fireEvent.click(screen.getByRole("tab", { name: "Variables" }));
    expect(screen.getByTestId("task-variables")).toHaveTextContent("Workflow instance");
    expect(screen.getByTestId("task-variables")).toHaveTextContent("inst-1");
  });

  it("offers a soft delete only for comment entries in the activity list", () => {
    mockActivity = [
      {
        id: "comment-c-1",
        kind: "COMMENT",
        actorId: "user-1",
        summary: "hello",
        createdAt: "2026-11-20T10:00:00Z",
      },
      {
        id: "task-created",
        kind: "TASK_CREATED",
        actorId: null,
        summary: "Task created",
        createdAt: "2026-11-20T09:00:00Z",
      },
    ];
    renderItem();

    fireEvent.click(screen.getByRole("tab", { name: "Activity" }));
    expect(screen.getByTestId("task-activity-list")).toHaveTextContent("hello");
    fireEvent.click(screen.getByTestId("task-comment-delete-c-1"));

    expect(deleteCommentMutate).toHaveBeenCalledWith("c-1", expect.anything());
    expect(screen.queryByTestId("task-comment-delete-task-created")).not.toBeInTheDocument();
  });

  it("explains a forbidden comment delete instead of showing a status code", async () => {
    mockActivity = [
      {
        id: "comment-c-2",
        kind: "COMMENT",
        actorId: "user-9",
        summary: "someone else",
        createdAt: "2026-11-20T10:00:00Z",
      },
    ];
    renderItem();

    fireEvent.click(screen.getByRole("tab", { name: "Activity" }));
    fireEvent.click(screen.getByTestId("task-comment-delete-c-2"));

    const mutate = deleteCommentMutate.mock.calls[0][1] as { onError: () => void };
    mutate.onError();

    expect(await screen.findByText("Only the author can delete this comment.")).toBeInTheDocument();
  });

  it("renders a server validation message under the comment field as text", async () => {
    renderItem();

    fireEvent.click(screen.getByRole("tab", { name: "Activity" }));
    fireEvent.change(screen.getByTestId("task-new-comment"), { target: { value: "a comment" } });
    fireEvent.click(screen.getByTestId("task-comment-submit"));

    const mutate = addCommentMutate.mock.calls[0][1] as {
      onError: (error: unknown) => void;
    };
    mutate.onError(
      new ApiError(400, "1 field is invalid.", undefined, undefined, [
        {
          field: "comment",
          message: "<script>alert(1)</script> comment must be at most 2000 characters",
          code: "Size",
        },
      ]),
    );

    const message = await screen.findByText(
      "<script>alert(1)</script> comment must be at most 2000 characters",
    );
    expect(message.tagName).toBe("P");
    expect(message.closest("#task-new-comment-error")).not.toBeNull();
    expect(document.querySelector("script")).toBeNull();
  });
});
