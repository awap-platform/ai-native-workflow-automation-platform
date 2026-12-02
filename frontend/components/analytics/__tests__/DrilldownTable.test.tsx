import { fireEvent, render, screen } from "@testing-library/react";

import { DrilldownTable } from "../DrilldownTable";
import type { AnalyticsDrilldownDto } from "../../../lib/api";
import { expectNoA11yViolations } from "../../../test-utils/a11y";

function drilldown(overrides: Partial<AnalyticsDrilldownDto> = {}): AnalyticsDrilldownDto {
  return {
    eventType: "TASK_COMPLETED",
    page: 0,
    size: 10,
    totalElements: 1,
    totalPages: 2,
    rows: [
      {
        id: "row-1",
        occurredAt: "2026-11-20T12:00:00Z",
        eventType: "TASK_COMPLETED",
        nodeId: "node-1",
        workflowInstanceId: "inst-1",
        taskId: "task-1",
        durationMs: 1500,
      },
    ],
    ...overrides,
  } as AnalyticsDrilldownDto;
}

describe("DrilldownTable", () => {
  it("renders the page summary and formatted duration", () => {
    render(
      <DrilldownTable data={drilldown()} onPrevious={jest.fn()} onNext={jest.fn()} />,
    );

    expect(screen.getByText(/page 1 of 2/i)).toBeInTheDocument();
    expect(screen.getByText("1.5 s")).toBeInTheDocument();
    expect(screen.getByTestId("drilldown-row-row-1")).toBeInTheDocument();
  });

  it("renders the empty state and disables unavailable pagination", () => {
    render(
      <DrilldownTable
        data={drilldown({ rows: [], totalElements: 0, totalPages: 0, page: 0 })}
        onPrevious={jest.fn()}
        onNext={jest.fn()}
      />,
    );

    expect(screen.getByText(/no sampled events/i)).toBeInTheDocument();
    expect(screen.getByRole("button", { name: /previous page/i })).toBeDisabled();
    expect(screen.getByRole("button", { name: /next page/i })).toBeDisabled();
  });

  it("calls the pagination callbacks", () => {
    const onPrevious = jest.fn();
    const onNext = jest.fn();
    render(
      <DrilldownTable
        data={drilldown({ page: 1, totalPages: 3 })}
        onPrevious={onPrevious}
        onNext={onNext}
      />,
    );

    fireEvent.click(screen.getByRole("button", { name: /previous page/i }));
    fireEvent.click(screen.getByRole("button", { name: /next page/i }));
    expect(onPrevious).toHaveBeenCalledTimes(1);
    expect(onNext).toHaveBeenCalledTimes(1);
  });

  it("has no accessibility violations", async () => {
    const { container } = render(
      <DrilldownTable data={drilldown()} onPrevious={jest.fn()} onNext={jest.fn()} />,
    );
    await expectNoA11yViolations(container);
  });
});
