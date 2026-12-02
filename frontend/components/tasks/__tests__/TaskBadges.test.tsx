import { screen } from "@testing-library/react";

import { SlaChip, TaskStatusBadge } from "../TaskBadges";
import type { TaskDto } from "../../../lib/api";
import { expectNoA11yViolations } from "../../../test-utils/a11y";
import { renderWithI18n } from "../../../test-utils/i18n";

const NOW = Date.parse("2026-11-20T12:00:00Z");

function task(overrides: Partial<TaskDto> = {}): TaskDto {
  return {
    id: "task-1",
    tenantId: "tenant-a",
    workflowInstanceId: "inst-1",
    title: "Approve leave",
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
    ...overrides,
  };
}

describe("TaskBadges", () => {
  it("renders a translated status badge", () => {
    renderWithI18n(<TaskStatusBadge status="ASSIGNED" />);
    expect(screen.getByTestId("task-status-ASSIGNED")).toHaveTextContent(/assigned/i);
  });

  it("falls back to a humanised unknown status", () => {
    renderWithI18n(<TaskStatusBadge status="WAITING_FOR_INPUT" />);
    expect(screen.getByTestId("task-status-WAITING_FOR_INPUT")).toHaveTextContent(
      "waiting for input",
    );
  });

  it("shows the SLA remaining and the breached state", () => {
    const { rerender } = renderWithI18n(
      <SlaChip task={task({ escalateAt: "2026-11-20T12:10:00Z" })} now={NOW} />,
    );
    expect(screen.getByTestId("task-sla-warning")).toBeInTheDocument();

    rerender(<SlaChip task={task({ escalateAt: "2026-11-20T11:00:00Z" })} now={NOW} />);
    expect(screen.getByTestId("task-sla-breached")).toBeInTheDocument();
  });

  it("shows a neutral chip when the task has no SLA", () => {
    renderWithI18n(<SlaChip task={task({ escalateAt: null })} now={NOW} />);
    expect(screen.getByTestId("task-sla-none")).toBeInTheDocument();
  });

  it("has no accessibility violations", async () => {
    const { container } = renderWithI18n(
      <div>
        <TaskStatusBadge status="APPROVED" />
        <SlaChip task={task()} now={NOW} />
      </div>,
    );
    await expectNoA11yViolations(container);
  });
});
