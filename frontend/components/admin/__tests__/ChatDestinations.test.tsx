import { QueryClient, QueryClientProvider } from "@tanstack/react-query";
import { fireEvent, render, screen, waitFor } from "@testing-library/react";
import type { ReactNode } from "react";
import * as api from "../../../lib/api";
import type { ChatDestinationDto } from "../../../lib/api";
import ChatDestinations from "../ChatDestinations";

jest.mock("../../../lib/api", () => {
  const actual = jest.requireActual("../../../lib/api");
  return {
    ...actual,
    listChatDestinations: jest.fn(),
    createChatDestination: jest.fn(),
    updateChatDestination: jest.fn(),
    toggleChatDestination: jest.fn(),
    deleteChatDestination: jest.fn(),
    testChatDestination: jest.fn(),
    testChatDestinationConnection: jest.fn(),
  };
});

const list = api.listChatDestinations as jest.MockedFunction<typeof api.listChatDestinations>;
const create = api.createChatDestination as jest.MockedFunction<typeof api.createChatDestination>;
const remove = api.deleteChatDestination as jest.MockedFunction<typeof api.deleteChatDestination>;
const testConnection = api.testChatDestinationConnection as jest.MockedFunction<
  typeof api.testChatDestinationConnection
>;
const toggle = api.toggleChatDestination as jest.MockedFunction<typeof api.toggleChatDestination>;
const testRow = api.testChatDestination as jest.MockedFunction<typeof api.testChatDestination>;
const URL = "https://hooks.slack.com/services/T000/B000/secret";

function destination(): ChatDestinationDto {
  return {
    id: "dest-1",
    channel: "SLACK",
    name: "Ops",
    webhookMasked: "https://hooks.slack.com/***",
    enabled: true,
    createdAt: "2026-06-01T09:00:00Z",
    updatedAt: "2026-06-01T09:00:00Z",
  };
}

function renderPage(): void {
  const client = new QueryClient({
    defaultOptions: { queries: { retry: false }, mutations: { retry: false } },
  });
  function Wrapper({ children }: { children: ReactNode }) {
    return <QueryClientProvider client={client}>{children}</QueryClientProvider>;
  }
  render(<ChatDestinations />, { wrapper: Wrapper });
}

describe("ChatDestinations", () => {
  beforeEach(() => {
    jest.clearAllMocks();
    document.cookie = "awap_role=TENANT_ADMIN; path=/";
  });

  afterEach(() => {
    document.cookie = "awap_role=; path=/; max-age=0";
  });

  it("creates a destination and shows the masked URL", async () => {
    list.mockResolvedValueOnce([]).mockResolvedValue([destination()]);
    create.mockResolvedValue(destination());
    renderPage();

    await screen.findByTestId("chat-destination-form");
    fireEvent.change(screen.getByTestId("destination-name"), { target: { value: "Ops" } });
    fireEvent.change(screen.getByTestId("destination-url"), { target: { value: URL } });
    fireEvent.click(screen.getByTestId("destination-create"));

    await waitFor(() =>
      expect(create).toHaveBeenCalledWith({ channel: "SLACK", name: "Ops", webhookUrl: URL }),
    );
    const row = await screen.findByTestId("chat-destination-row-dest-1");
    expect(row).toHaveTextContent("https://hooks.slack.com/***");
    expect(row).not.toHaveTextContent("secret");
    expect(screen.getByTestId("destination-url")).toHaveValue("");
  });

  it("cancels delete confirmation and keeps the row", async () => {
    list.mockResolvedValue([destination()]);
    renderPage();

    await screen.findByTestId("chat-destination-row-dest-1");
    fireEvent.click(screen.getByTestId("chat-destination-delete-dest-1"));
    expect(remove).not.toHaveBeenCalled();
    expect(screen.getByTestId("chat-destination-row-dest-1")).toBeInTheDocument();
    fireEvent.click(screen.getByTestId("chat-destination-cancel-delete-dest-1"));
    expect(screen.getByTestId("chat-destination-row-dest-1")).toBeInTheDocument();
    expect(screen.queryByTestId("chat-destination-confirm-delete-dest-1")).toBeNull();
  });

  it("shows a connection failure with the server detail and keeps the form", async () => {
    list.mockResolvedValue([]);
    testConnection.mockRejectedValue(new Error("webhookUrl is not allowed for TEAMS."));
    renderPage();

    await screen.findByTestId("chat-destination-form");
    fireEvent.change(screen.getByTestId("destination-channel"), { target: { value: "TEAMS" } });
    fireEvent.change(screen.getByTestId("destination-name"), { target: { value: "Ops" } });
    fireEvent.change(screen.getByTestId("destination-url"), { target: { value: URL } });
    fireEvent.click(screen.getByTestId("destination-test"));

    expect(await screen.findByTestId("chat-destination-test-detail")).toHaveTextContent(
      "webhookUrl is not allowed for TEAMS.",
    );
    expect(screen.getByTestId("destination-url")).toHaveValue(URL);
    expect(screen.getByTestId("destination-name")).toHaveValue("Ops");
    expect(create).not.toHaveBeenCalled();
  });

  it("shows a server error on create failure and supports toggle, row test and confirmed delete", async () => {
    list.mockResolvedValue([destination()]);
    create.mockRejectedValue("boom");
    toggle.mockResolvedValue({ ...destination(), enabled: false });
    testRow.mockResolvedValue({ ok: true, detail: "Connection succeeded." });
    remove.mockResolvedValue();
    renderPage();

    fireEvent.change(await screen.findByTestId("destination-name"), { target: { value: "Ops" } });
    fireEvent.change(screen.getByTestId("destination-url"), { target: { value: URL } });
    fireEvent.click(screen.getByTestId("destination-create"));
    expect(await screen.findByTestId("chat-destination-error")).toHaveTextContent(
      "The request failed.",
    );

    fireEvent.click(screen.getByTestId("chat-destination-toggle-dest-1"));
    await waitFor(() => expect(toggle).toHaveBeenCalledWith("dest-1"));
    fireEvent.click(screen.getByTestId("chat-destination-test-dest-1"));
    expect(await screen.findByTestId("chat-destination-test-detail")).toHaveTextContent(
      "Connection succeeded.",
    );

    testRow.mockRejectedValue(new Error("Probe failed"));
    fireEvent.click(screen.getByTestId("chat-destination-test-dest-1"));
    await waitFor(() =>
      expect(screen.getByTestId("chat-destination-test-detail")).toHaveTextContent("Probe failed"),
    );

    fireEvent.click(screen.getByTestId("chat-destination-delete-dest-1"));
    fireEvent.click(screen.getByTestId("chat-destination-confirm-delete-dest-1"));
    await waitFor(() => expect(remove).toHaveBeenCalledWith("dest-1"));
  });

  it("shows the error state when loading fails and retries", async () => {
    list.mockRejectedValueOnce(new Error("Network down")).mockResolvedValue([]);
    renderPage();
    const error = await screen.findByTestId("error-state");
    expect(error).toHaveTextContent("Failed to load chat destinations.");
    fireEvent.click(screen.getByRole("button", { name: /retry/i }));
    await waitFor(() => expect(list).toHaveBeenCalledTimes(2));
  });

  it("shows a successful test-connection result", async () => {
    list.mockResolvedValue([]);
    testConnection.mockResolvedValue({ ok: true, detail: "Connection succeeded." });
    renderPage();
    await screen.findByTestId("chat-destination-form");
    fireEvent.change(screen.getByTestId("destination-url"), { target: { value: URL } });
    fireEvent.click(screen.getByTestId("destination-test"));
    expect(await screen.findByTestId("chat-destination-test-detail")).toHaveTextContent(
      "Connection succeeded.",
    );
  });

  it("renders a read-only state for non-admin sessions", () => {
    document.cookie = "awap_role=EMPLOYEE; path=/";
    renderPage();
    expect(screen.getByTestId("chat-destinations-readonly")).toHaveTextContent(
      "Only a tenant administrator",
    );
    expect(list).not.toHaveBeenCalled();
  });
});
