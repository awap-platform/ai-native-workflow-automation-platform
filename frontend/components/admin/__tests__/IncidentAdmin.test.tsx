import { QueryClient, QueryClientProvider } from "@tanstack/react-query";
import { act, fireEvent, render, screen, waitFor, within } from "@testing-library/react";
import type { ReactNode } from "react";
import * as api from "../../../lib/api";
import type { IncidentDetailDto, IncidentSummaryDto } from "../../../lib/api";
import { formatUtcDateTime } from "../../../lib/format";
import IncidentAdmin from "../IncidentAdmin";

jest.mock("../../../lib/api", () => {
  const actual = jest.requireActual("../../../lib/api");
  return {
    ...actual,
    listIncidents: jest.fn(),
    getIncident: jest.fn(),
    acknowledgeIncident: jest.fn(),
    resolveIncident: jest.fn(),
    closeIncident: jest.fn(),
  };
});

const listIncidents = api.listIncidents as jest.MockedFunction<typeof api.listIncidents>;
const getIncident = api.getIncident as jest.MockedFunction<typeof api.getIncident>;
const acknowledgeIncident = api.acknowledgeIncident as jest.MockedFunction<
  typeof api.acknowledgeIncident
>;
const resolveIncident = api.resolveIncident as jest.MockedFunction<typeof api.resolveIncident>;
const closeIncident = api.closeIncident as jest.MockedFunction<typeof api.closeIncident>;

function incident(overrides: Partial<IncidentSummaryDto> = {}): IncidentSummaryDto {
  return {
    id: "inc-1",
    tenantId: "tenant-1",
    title: "Tenant outage",
    summary: null,
    severity: "SEV1",
    defaultSeverity: "SEV1",
    overrideApplied: false,
    overrideJustification: null,
    impact: ["TENANT_WIDE_OUTAGE"],
    status: "OPEN",
    openedAt: "2026-06-12T10:00:00Z",
    acknowledgedAt: null,
    resolvedAt: null,
    closedAt: null,
    responseDueAt: "2026-06-12T10:15:00Z",
    resolutionDueAt: "2026-06-12T14:00:00Z",
    version: 0,
    createdAt: "2026-06-12T10:00:00Z",
    updatedAt: "2026-06-12T10:00:00Z",
    ...overrides,
  };
}

function detail(summary: IncidentSummaryDto): IncidentDetailDto {
  return {
    incident: summary,
    timeline: [
      {
        id: "evt-1",
        eventType: "OPENED",
        actorId: "user-1",
        detail: "severity=SEV1",
        occurredAt: "2026-06-12T10:00:00Z",
      },
      {
        id: "evt-2",
        eventType: "ACKNOWLEDGED",
        actorId: "user-1",
        detail: null,
        occurredAt: "2026-06-12T10:05:00Z",
      },
    ],
  };
}

function renderPage(): void {
  const client = new QueryClient({
    defaultOptions: { queries: { retry: false }, mutations: { retry: false } },
  });
  function Wrapper({ children }: { children: ReactNode }) {
    return <QueryClientProvider client={client}>{children}</QueryClientProvider>;
  }
  render(<IncidentAdmin />, { wrapper: Wrapper });
}

function asRole(role: string): void {
  document.cookie = `awap_role=${role}; path=/`;
}

describe("IncidentAdmin", () => {
  beforeEach(() => {
    jest.clearAllMocks();
    asRole("TENANT_ADMIN");
  });

  afterEach(() => {
    document.cookie = "awap_role=; path=/; max-age=0";
  });

  it("renders the loading state then list, severity badge and due timers", async () => {
    listIncidents.mockResolvedValue([
      incident(),
      incident({
        id: "inc-2",
        title: "Minor defect",
        severity: "SEV3",
        defaultSeverity: "SEV3",
        status: "RESOLVED",
      }),
    ]);
    renderPage();

    expect(screen.getByTestId("loading-state")).toBeInTheDocument();
    const row = await screen.findByTestId("incident-row-inc-1");
    expect(within(row).getByText("Tenant outage")).toBeInTheDocument();
    expect(screen.getByTestId("incident-severity-inc-1")).toHaveTextContent("SEV1");
    expect(screen.getByTestId("incident-severity-inc-2")).toHaveTextContent("SEV3");
    expect(screen.getByTestId("incident-status-inc-1")).toHaveTextContent("OPEN");
    expect(screen.getByTestId("incident-response-due-inc-1")).toHaveTextContent(
      formatUtcDateTime("2026-06-12T10:15:00Z"),
    );
    expect(screen.getByTestId("incident-resolution-due-inc-1")).toHaveTextContent(
      formatUtcDateTime("2026-06-12T14:00:00Z"),
    );
  });

  it("shows an empty state and hides the page from a non-admin session", async () => {
    listIncidents.mockResolvedValue([]);
    renderPage();
    expect(await screen.findByTestId("incident-empty")).toBeInTheDocument();

    asRole("EMPLOYEE");
    renderPage();
    expect(screen.getByTestId("forbidden-state")).toBeInTheDocument();
  });

  it("shows an error state and retry when the list request fails", async () => {
    listIncidents.mockRejectedValueOnce(new Error("network down")).mockResolvedValue([incident()]);
    renderPage();

    const error = await screen.findByTestId("error-state");
    expect(error).toHaveTextContent("Failed to load incidents.");
    fireEvent.click(screen.getByRole("button", { name: "Retry" }));

    expect(await screen.findByTestId("incident-row-inc-1")).toBeInTheDocument();
    expect(listIncidents).toHaveBeenCalledTimes(2);
  });

  it("loads and renders the incident detail timeline on View", async () => {
    const summary = incident();
    listIncidents.mockResolvedValue([summary]);
    let resolveDetail: ((value: IncidentDetailDto) => void) | undefined;
    getIncident.mockImplementation(
      () =>
        new Promise<IncidentDetailDto>((resolve) => {
          resolveDetail = resolve;
        }),
    );
    renderPage();

    fireEvent.click(await screen.findByTestId("incident-view-inc-1"));
    expect(await screen.findByTestId("incident-detail-loading")).toBeInTheDocument();
    await act(async () => {
      resolveDetail?.(detail(summary));
    });

    expect(await screen.findByTestId("incident-timeline")).toBeInTheDocument();
    expect(screen.getByTestId("incident-detail-severity")).toHaveTextContent("SEV1");
    expect(screen.getByTestId("incident-detail-status")).toHaveTextContent("OPEN");
    expect(screen.getByTestId("incident-event-evt-1")).toHaveTextContent("severity=SEV1");
    expect(screen.getByTestId("incident-event-evt-2")).toHaveTextContent("ACKNOWLEDGED");
  });

  it("recovers from a detail request failure with retry", async () => {
    const summary = incident();
    listIncidents.mockResolvedValue([summary]);
    getIncident.mockRejectedValueOnce(new Error("timeline offline")).mockResolvedValue(detail(summary));
    renderPage();

    fireEvent.click(await screen.findByTestId("incident-view-inc-1"));
    expect(await screen.findByTestId("error-state")).toHaveTextContent(
      "Failed to load the incident timeline.",
    );
    fireEvent.click(screen.getByRole("button", { name: "Retry" }));
    expect(await screen.findByTestId("incident-timeline")).toBeInTheDocument();
  });

  it("acknowledges, resolves and closes from the row actions", async () => {
    const open = incident();
    const acknowledged = incident({ id: "inc-2", status: "ACKNOWLEDGED" });
    const resolved = incident({ id: "inc-3", status: "RESOLVED" });
    const closed = incident({ id: "inc-4", status: "CLOSED" });
    listIncidents.mockResolvedValue([open, acknowledged, resolved, closed]);
    acknowledgeIncident.mockResolvedValue(detail({ ...open, status: "ACKNOWLEDGED" }));
    resolveIncident.mockResolvedValue(detail({ ...acknowledged, status: "RESOLVED" }));
    closeIncident.mockResolvedValue(detail({ ...resolved, status: "CLOSED" }));
    getIncident.mockImplementation(async (id: string) => {
      const found = [open, acknowledged, resolved, closed].find((row) => row.id === id) ?? open;
      return detail(found);
    });
    renderPage();

    fireEvent.click(await screen.findByTestId("incident-ack-inc-1"));
    await waitFor(() => expect(acknowledgeIncident).toHaveBeenCalledWith("inc-1"));
    fireEvent.click(screen.getByTestId("incident-resolve-inc-2"));
    await waitFor(() => expect(resolveIncident).toHaveBeenCalledWith("inc-2"));
    fireEvent.click(screen.getByTestId("incident-close-inc-3"));
    await waitFor(() => expect(closeIncident).toHaveBeenCalledWith("inc-3"));
    expect(screen.getByTestId("incident-timeline")).toBeInTheDocument();
  });

  it("shows the server detail when a transition fails", async () => {
    listIncidents.mockResolvedValue([incident()]);
    acknowledgeIncident.mockRejectedValue(new Error("incident was modified by another request"));
    renderPage();

    fireEvent.click(await screen.findByTestId("incident-ack-inc-1"));
    expect(await screen.findByTestId("incident-action-error")).toHaveTextContent(
      "incident was modified by another request",
    );

    acknowledgeIncident.mockRejectedValue("unknown failure");
    fireEvent.click(screen.getByTestId("incident-ack-inc-1"));
    await waitFor(() =>
      expect(screen.getByTestId("incident-action-error")).toHaveTextContent(
        "The incident request failed. No change was made.",
      ),
    );
  });
});
