import { fireEvent, screen } from "@testing-library/react";

import SessionTimeoutWarning from "../SessionTimeoutWarning";
import { expectNoA11yViolations } from "../../../test-utils/a11y";
import { renderWithI18n } from "../../../test-utils/i18n";

const mockReplace = jest.fn();
const mockRefresh = jest.fn();
const mockLogout = jest.fn();
let mockExpiry: number | null = null;

jest.mock("next/navigation", () => ({
  useRouter: () => ({ replace: mockReplace }),
}));
jest.mock("../../../lib/session", () => ({
  useSessionExpiry: () => mockExpiry,
}));
jest.mock("../../../lib/api", () => ({
  refreshSession: (...args: unknown[]) => mockRefresh(...args),
}));
jest.mock("../../../lib/auth", () => ({
  logoutSafely: (...args: unknown[]) => mockLogout(...args),
}));

describe("SessionTimeoutWarning", () => {
  beforeEach(() => {
    jest.clearAllMocks();
    mockExpiry = null;
  });

  it("renders nothing without a session expiry", () => {
    const { container } = renderWithI18n(<SessionTimeoutWarning />);
    expect(container).toBeEmptyDOMElement();
  });

  it("shows the countdown and refreshes the session", async () => {
    mockExpiry = Date.now() + 30_000;
    mockRefresh.mockResolvedValue(true);
    renderWithI18n(<SessionTimeoutWarning />);

    expect(screen.getByTestId("session-timeout-warning")).toBeInTheDocument();
    fireEvent.click(screen.getByRole("button", { name: /stay signed in/i }));
    expect(mockRefresh).toHaveBeenCalledTimes(1);
    expect(mockReplace).not.toHaveBeenCalled();
  });

  it("redirects to login when the refresh fails", async () => {
    mockExpiry = Date.now() + 30_000;
    mockRefresh.mockResolvedValue(false);
    renderWithI18n(<SessionTimeoutWarning />);

    fireEvent.click(screen.getByRole("button", { name: /stay signed in/i }));
    await screen.findByTestId("session-timeout-warning");
    expect(mockReplace).toHaveBeenCalledWith("/?reason=expired");
  });

  it("signs out on request", () => {
    mockExpiry = Date.now() + 30_000;
    renderWithI18n(<SessionTimeoutWarning />);
    fireEvent.click(screen.getByRole("button", { name: /sign out/i }));
    expect(mockLogout).toHaveBeenCalledTimes(1);
  });

  it("has no accessibility violations", async () => {
    mockExpiry = Date.now() + 30_000;
    const { container } = renderWithI18n(<SessionTimeoutWarning />);
    await expectNoA11yViolations(container);
  });
});
