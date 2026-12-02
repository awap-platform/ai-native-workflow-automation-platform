import { render, screen } from "@testing-library/react";

import { GuardrailWarnings } from "../GuardrailWarnings";
import type { CopilotWarningDto } from "../../../lib/api";
import { expectNoA11yViolations } from "../../../test-utils/a11y";

const warning: CopilotWarningDto = {
  code: "PII_REDACTED",
  message: "Personal data was redacted.",
  severity: "warning",
};

describe("GuardrailWarnings", () => {
  it("renders nothing when there are no warnings", () => {
    const { container } = render(<GuardrailWarnings warnings={[]} guardrail={null} />);
    expect(container).toBeEmptyDOMElement();
  });

  it("renders warnings with a status role and code", () => {
    render(<GuardrailWarnings warnings={[warning]} />);
    expect(screen.getByRole("status")).toHaveTextContent("PII_REDACTED");
  });

  it("adds the unavailable notice when the guardrail classifier is down", () => {
    render(
      <GuardrailWarnings
        warnings={[]}
        guardrail={{ unavailable: true } as never}
      />,
    );
    expect(screen.getByRole("status")).toHaveTextContent("GUARDRAIL_UNAVAILABLE");
  });

  it("renders errors as alerts", () => {
    render(<GuardrailWarnings warnings={[{ ...warning, severity: "error" }]} />);
    expect(screen.getByRole("alert")).toBeInTheDocument();
  });

  it("has no accessibility violations", async () => {
    const { container } = render(<GuardrailWarnings warnings={[warning]} />);
    await expectNoA11yViolations(container);
  });
});
