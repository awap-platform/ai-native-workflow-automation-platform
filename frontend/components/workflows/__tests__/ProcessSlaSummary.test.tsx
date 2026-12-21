import { render, screen } from "@testing-library/react";
import ProcessSlaSummary from "../ProcessSlaSummary";

describe("ProcessSlaSummary", () => {
  it("shows the target and warning offsets of the configured policy", () => {
    render(
      <ProcessSlaSummary
        definitionJson={JSON.stringify({
          processSla: { targetMinutes: 90, warningOffsetsMinutes: [15, 30] },
        })}
      />,
    );

    expect(screen.getByRole("heading", { name: "Process SLA" })).toBeInTheDocument();
    expect(screen.getByTestId("process-sla-target")).toHaveTextContent("Target: 1h 30m from start.");
    expect(screen.getByTestId("process-sla-warnings")).toHaveTextContent(
      "Warnings: 15m, 30m before the deadline.",
    );
  });

  it("shows a neutral state when no policy is declared", () => {
    render(<ProcessSlaSummary definitionJson={JSON.stringify({ nodes: [] })} />);

    expect(screen.getByTestId("process-sla-empty")).toHaveTextContent(
      "No process SLA configured.",
    );
    expect(screen.queryByTestId("process-sla-target")).not.toBeInTheDocument();
    expect(screen.queryByTestId("process-sla-warnings")).not.toBeInTheDocument();
  });

  it("treats an unreadable policy as absent", () => {
    render(
      <ProcessSlaSummary
        definitionJson={JSON.stringify({ processSla: { targetSeconds: -1 } })}
      />,
    );

    expect(screen.getByTestId("process-sla-empty")).toBeInTheDocument();
  });
});
