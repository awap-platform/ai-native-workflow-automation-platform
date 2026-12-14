import { render, screen } from "@testing-library/react";

import type { CopilotAuditEntry } from "../../../lib/copilot";
import { AuditPanel } from "../AuditPanel";

function entry(overrides: Partial<CopilotAuditEntry> = {}): CopilotAuditEntry {
  return {
    requestId: "req-1",
    action: "chat",
    outcome: "SUCCESS",
    confidence: 0.9,
    requiresHumanApproval: false,
    toolCalls: [],
    decision: null,
    proposalId: null,
    proposalHash: null,
    correlationId: "corr-1",
    idempotencyKey: null,
    promptKey: "chat",
    promptVersion: "v1",
    model: "production-router",
    retrievedDocumentIds: [],
    ...overrides,
  } as CopilotAuditEntry;
}

describe("AuditPanel", () => {
  it("renders nothing without entries", () => {
    const { container } = render(<AuditPanel entries={[]} />);
    expect(container).toBeEmptyDOMElement();
  });

  it("renders a single request summary and fallbacks for missing metadata", () => {
    render(<AuditPanel entries={[entry({ outcome: null, correlationId: "", model: null })]} />);

    expect(screen.getByTestId("copilot-audit")).toBeInTheDocument();
    expect(screen.getByText("Audit trail (1 request)")).toBeInTheDocument();
    expect(screen.getByText("UNKNOWN")).toBeInTheDocument();
    expect(screen.getAllByText("n/a").length).toBeGreaterThanOrEqual(2);
    expect(screen.getByText("No tool calls.")).toBeInTheDocument();
    expect(screen.queryByText("Decision")).not.toBeInTheDocument();
    expect(screen.queryByText("Proposal hash")).not.toBeInTheDocument();
    expect(screen.queryByText("HITL")).not.toBeInTheDocument();
  });

  it("renders HITL, decision, proposal hash and ok/failed tool calls for multiple requests", () => {
    const entries = [
      entry({
        requestId: "req-1",
        action: "start_workflow",
        outcome: "HITL",
        confidence: 0.82,
        requiresHumanApproval: true,
        decision: "PROPOSED",
        proposalHash: "abc123",
        toolCalls: [
          { name: "find_workflow", ok: true, error: null },
          { name: "create_workflow_instance", ok: false, error: "denied" },
        ] as unknown as CopilotAuditEntry["toolCalls"],
      }),
      entry({ requestId: "req-2", action: "chat", confidence: 0.5 }),
    ];
    render(<AuditPanel entries={entries} />);

    expect(screen.getByText("Audit trail (2 requests)")).toBeInTheDocument();
    expect(screen.getAllByTestId("copilot-audit-entry")).toHaveLength(2);
    expect(screen.getAllByText("HITL").length).toBeGreaterThanOrEqual(1);
    expect(screen.getByText("Decision")).toBeInTheDocument();
    expect(screen.getByText("PROPOSED")).toBeInTheDocument();
    expect(screen.getByText("Proposal hash")).toBeInTheDocument();
    expect(screen.getByText("abc123")).toBeInTheDocument();
    expect(screen.getByText("ok")).toBeInTheDocument();
    expect(screen.getByText("failed")).toBeInTheDocument();
    expect(screen.getByText("denied")).toBeInTheDocument();
  });
});
