import { fireEvent, screen } from "@testing-library/react";

import AccessSummary from "../AccessSummary";
import { dismissAccessSummary } from "../../../lib/onboarding";
import { expectNoA11yViolations } from "../../../test-utils/a11y";
import { renderWithI18n } from "../../../test-utils/i18n";

jest.mock("../../../lib/hooks/useActiveRole", () => ({ useActiveRole: () => "MANAGER" }));
jest.mock("../../../lib/hooks/useActiveTenant", () => ({ useActiveTenant: () => "Acme" }));
jest.mock("../../../lib/hooks/resources", () => ({
  useTasks: () => ({ data: [{ id: "t1" }, { id: "t2" }] }),
  useWorkflowInstances: () => ({ data: [{ id: "i1" }] }),
}));
jest.mock("../../../lib/onboarding", () => ({
  dismissAccessSummary: jest.fn(),
  isAccessSummaryDismissed: () => false,
  subscribeAccessSummary: () => () => undefined,
}));

describe("AccessSummary", () => {
  it("renders the role, tenant and real counts", () => {
    renderWithI18n(<AccessSummary />);

    expect(screen.getByTestId("access-summary")).toBeInTheDocument();
    expect(screen.getByText(/MANAGER/)).toBeInTheDocument();
    expect(screen.getByText(/Acme/)).toBeInTheDocument();
    expect(screen.getByText(/2/)).toBeInTheDocument();
  });

  it("dismisses the summary", () => {
    renderWithI18n(<AccessSummary />);
    fireEvent.click(screen.getByTestId("access-summary-dismiss"));
    expect(dismissAccessSummary).toHaveBeenCalled();
  });

  it("links to the inbox, workflows and copilot", () => {
    renderWithI18n(<AccessSummary />);
    expect(screen.getByRole("link", { name: /inbox/i })).toHaveAttribute("href", "/tasks");
    expect(screen.getByRole("link", { name: /workflow/i })).toHaveAttribute("href", "/workflows");
    expect(screen.getByRole("link", { name: /copilot/i })).toHaveAttribute("href", "/copilot");
  });

  it("has no accessibility violations", async () => {
    const { container } = renderWithI18n(<AccessSummary />);
    await expectNoA11yViolations(container);
  });
});
