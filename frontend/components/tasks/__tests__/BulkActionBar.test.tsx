import { fireEvent, screen } from "@testing-library/react";

import BulkActionBar from "../BulkActionBar";
import { expectNoA11yViolations } from "../../../test-utils/a11y";
import { renderWithI18n } from "../../../test-utils/i18n";

describe("BulkActionBar", () => {
  it("does not render when nothing is selected", () => {
    const { container } = renderWithI18n(
      <BulkActionBar count={0} busy={false} onClear={jest.fn()} onAction={jest.fn()} />,
    );
    expect(container).toBeEmptyDOMElement();
  });

  it("applies an action to the current selection", () => {
    const onAction = jest.fn();
    renderWithI18n(
      <BulkActionBar count={2} busy={false} onClear={jest.fn()} onAction={onAction} />,
    );

    fireEvent.click(screen.getByTestId("task-bulk-approve"));
    fireEvent.click(screen.getByTestId("task-bulk-complete"));
    fireEvent.click(screen.getByTestId("task-bulk-claim"));

    expect(onAction.mock.calls).toEqual([["approve"], ["complete"], ["claim"]]);
  });

  it("requires an assignee before enabling the assign action", () => {
    const onAction = jest.fn();
    renderWithI18n(
      <BulkActionBar count={1} busy={false} onClear={jest.fn()} onAction={onAction} />,
    );

    expect(screen.getByTestId("task-bulk-assign")).toBeDisabled();
    fireEvent.change(screen.getByTestId("task-bulk-assignee"), {
      target: { value: "user-9" },
    });
    fireEvent.click(screen.getByTestId("task-bulk-assign"));
    expect(onAction).toHaveBeenCalledWith("assign", "user-9");
  });

  it("disables every action while a batch is running", () => {
    renderWithI18n(
      <BulkActionBar count={1} busy onClear={jest.fn()} onAction={jest.fn()} />,
    );
    expect(screen.getByTestId("task-bulk-approve")).toBeDisabled();
    expect(screen.getByTestId("task-bulk-complete")).toBeDisabled();
    expect(screen.getByTestId("task-bulk-claim")).toBeDisabled();
  });

  it("has no accessibility violations", async () => {
    const { container } = renderWithI18n(
      <BulkActionBar count={3} busy={false} onClear={jest.fn()} onAction={jest.fn()} />,
    );
    await expectNoA11yViolations(container);
  });
});
