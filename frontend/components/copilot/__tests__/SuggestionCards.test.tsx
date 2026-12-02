import { fireEvent, render, screen } from "@testing-library/react";

import { SuggestionCards } from "../SuggestionCards";
import { expectNoA11yViolations } from "../../../test-utils/a11y";

describe("SuggestionCards", () => {
  it("emits the selected prompt", () => {
    const onSelect = jest.fn();
    render(<SuggestionCards onSelect={onSelect} />);

    fireEvent.click(screen.getByTestId("copilot-suggestion-tasks"));
    expect(onSelect).toHaveBeenCalledWith("Show my open tasks");
  });

  it("disables every suggestion while a request is in flight", () => {
    render(<SuggestionCards onSelect={jest.fn()} disabled />);
    expect(screen.getByTestId("copilot-suggestion-tasks")).toBeDisabled();
  });

  it("has no accessibility violations", async () => {
    const { container } = render(<SuggestionCards onSelect={jest.fn()} />);
    await expectNoA11yViolations(container);
  });
});
