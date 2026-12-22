import { QueryClient, QueryClientProvider } from "@tanstack/react-query";
import { fireEvent, render, screen, waitFor } from "@testing-library/react";
import type { ReactNode } from "react";
import * as api from "../../../lib/api";
import type { NotificationPreferencesDto } from "../../../lib/api";
import NotificationSettings from "../NotificationSettings";

jest.mock("../../../lib/api", () => {
  const actual = jest.requireActual("../../../lib/api");
  return {
    ...actual,
    listNotificationPreferences: jest.fn(),
    updateNotificationPreferences: jest.fn(),
  };
});

const listPreferences = api.listNotificationPreferences as jest.MockedFunction<
  typeof api.listNotificationPreferences
>;
const updatePreferences = api.updateNotificationPreferences as jest.MockedFunction<
  typeof api.updateNotificationPreferences
>;

function preferences(): NotificationPreferencesDto {
  const pairs: Array<[string, string]> = [
    ["SECURITY", "EMAIL"],
    ["SECURITY", "WEB"],
    ["SLA", "EMAIL"],
    ["SLA", "WEB"],
    ["TASK", "EMAIL"],
    ["TASK", "WEB"],
    ["WORKFLOW", "EMAIL"],
    ["WORKFLOW", "WEB"],
    ["SYSTEM", "EMAIL"],
    ["SYSTEM", "WEB"],
  ];
  const defaults = pairs.map(([category, channel]) => ({ category, channel, enabled: true }));
  return { tenantId: "tenant-1", defaults, preferences: [] };
}

function renderPage(): void {
  const client = new QueryClient({
    defaultOptions: { queries: { retry: false }, mutations: { retry: false } },
  });
  function Wrapper({ children }: { children: ReactNode }) {
    return <QueryClientProvider client={client}>{children}</QueryClientProvider>;
  }
  render(<NotificationSettings />, { wrapper: Wrapper });
}

describe("NotificationSettings", () => {
  beforeEach(() => {
    jest.clearAllMocks();
    document.cookie = "awap_role=TENANT_ADMIN; path=/";
    listPreferences.mockResolvedValue(preferences());
    updatePreferences.mockResolvedValue(preferences());
  });

  afterEach(() => {
    document.cookie = "awap_role=; path=/; max-age=0";
  });

  it("toggles a channel, marks defaults and submits the exact payload", async () => {
    renderPage();

    const sms = await screen.findByTestId("toggle-TASK-SMS");
    expect(screen.getByTestId("default-TASK-EMAIL")).toHaveTextContent("default");
    expect(sms).not.toBeChecked();
    fireEvent.click(sms);
    expect(sms).toBeChecked();

    fireEvent.click(screen.getByRole("button", { name: "Save preferences" }));
    await waitFor(() => expect(updatePreferences).toHaveBeenCalledTimes(1));
    const payload = updatePreferences.mock.calls[0]?.[0];
    expect(payload?.preferences).toHaveLength(35);
    expect(payload?.preferences).toContainEqual({
      category: "TASK",
      channel: "SMS",
      enabled: true,
    });
    expect(payload?.preferences).toContainEqual({
      category: "SECURITY",
      channel: "EMAIL",
      enabled: true,
    });
    expect(payload?.preferences).toContainEqual({
      category: "SLA",
      channel: "WEB",
      enabled: true,
    });
  });

  it("keeps the previous state and shows the error when the PUT fails", async () => {
    updatePreferences.mockRejectedValue(new Error("Forbidden by policy"));
    renderPage();

    const sms = await screen.findByTestId("toggle-TASK-SMS");
    fireEvent.click(sms);
    fireEvent.click(screen.getByRole("button", { name: "Save preferences" }));

    expect(await screen.findByRole("alert")).toHaveTextContent("Forbidden by policy");
    expect(screen.getByTestId("toggle-TASK-SMS")).toBeChecked();
  });

  it("renders a read-only state for non-admin sessions", () => {
    document.cookie = "awap_role=EMPLOYEE; path=/";
    renderPage();

    expect(screen.getByTestId("notification-settings-readonly")).toHaveTextContent(
      "Only a tenant administrator",
    );
    expect(listPreferences).not.toHaveBeenCalled();
    expect(screen.queryByTestId("toggle-TASK-SMS")).toBeNull();
  });
});
