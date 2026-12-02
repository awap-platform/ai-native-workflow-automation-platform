import { fireEvent, screen } from "@testing-library/react";

import TaskFilters from "../TaskFilters";
import { DEFAULT_INBOX_QUERY, type InboxCounts } from "../../../lib/tasks/inbox";
import { expectNoA11yViolations } from "../../../test-utils/a11y";
import { renderWithI18n } from "../../../test-utils/i18n";

const counts: InboxCounts = {
  total: 10,
  open: 4,
  completed: 2,
  mine: 3,
  unassigned: 1,
  overdue: 1,
};

function renderFilters(overrides: Partial<React.ComponentProps<typeof TaskFilters>> = {}) {
  const onChange = jest.fn();
  const onSaveView = jest.fn();
  const view = renderWithI18n(
    <TaskFilters
      query={DEFAULT_INBOX_QUERY}
      counts={counts}
      savedViews={[]}
      onChange={onChange}
      onSaveView={onSaveView}
      onApplyView={jest.fn()}
      onDeleteView={jest.fn()}
      {...overrides}
    />,
  );
  return { ...view, onChange, onSaveView };
}

describe("TaskFilters", () => {
  it("renders filter chips with their counts and active state", () => {
    renderFilters();

    expect(screen.getByTestId("task-filter-open")).toHaveAttribute("aria-pressed", "true");
    expect(screen.getByTestId("task-filter-mine")).toHaveAttribute("aria-pressed", "false");
    expect(screen.getByTestId("task-filter-mine")).toHaveTextContent("3");
  });

  it("emits a new query when a filter or the search text changes", () => {
    const { onChange } = renderFilters();

    fireEvent.click(screen.getByTestId("task-filter-mine"));
    expect(onChange).toHaveBeenCalledWith({ ...DEFAULT_INBOX_QUERY, filter: "mine" });

    fireEvent.change(screen.getByTestId("task-search"), { target: { value: "leave" } });
    expect(onChange).toHaveBeenCalledWith({ ...DEFAULT_INBOX_QUERY, search: "leave" });
  });

  it("requires a non-empty view name before saving", () => {
    const { onSaveView } = renderFilters();

    expect(screen.getByTestId("task-view-save")).toBeDisabled();
    fireEvent.change(screen.getByTestId("task-view-name"), { target: { value: "My view" } });
    fireEvent.click(screen.getByTestId("task-view-save"));
    expect(onSaveView).toHaveBeenCalledWith("My view");
  });

  it("renders saved views with an accessible delete action", () => {
    const onApplyView = jest.fn();
    const onDeleteView = jest.fn();
    renderWithI18n(
      <TaskFilters
        query={DEFAULT_INBOX_QUERY}
        counts={counts}
        savedViews={[{ id: "v1", name: "Urgent", query: DEFAULT_INBOX_QUERY }]}
        onChange={jest.fn()}
        onSaveView={jest.fn()}
        onApplyView={onApplyView}
        onDeleteView={onDeleteView}
      />,
    );

    fireEvent.click(screen.getByRole("button", { name: "Urgent" }));
    expect(onApplyView).toHaveBeenCalledWith(expect.objectContaining({ id: "v1" }));

    fireEvent.click(screen.getByRole("button", { name: /delete view urgent/i }));
    expect(onDeleteView).toHaveBeenCalledWith("v1");
  });

  it("has no accessibility violations", async () => {
    const { container } = renderFilters();
    await expectNoA11yViolations(container);
  });
});
