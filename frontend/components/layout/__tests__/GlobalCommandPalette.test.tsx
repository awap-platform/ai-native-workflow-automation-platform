import { fireEvent, screen } from "@testing-library/react";

import GlobalCommandPalette from "../GlobalCommandPalette";
import { expectNoA11yViolations } from "../../../test-utils/a11y";
import { renderWithI18n } from "../../../test-utils/i18n";

const mockPush = jest.fn();
const mockToggleTheme = jest.fn();
const mockLogout = jest.fn();

jest.mock("next/navigation", () => ({
  useRouter: () => ({ push: mockPush }),
}));
jest.mock("../../../lib/theme", () => ({
  useTheme: () => ({ toggleTheme: mockToggleTheme }),
}));
jest.mock("../../../lib/auth", () => ({
  logoutSafely: () => mockLogout(),
}));

describe("GlobalCommandPalette", () => {
  beforeEach(() => {
    jest.clearAllMocks();
  });

  it("renders nothing when closed", () => {
    const { container } = renderWithI18n(
      <GlobalCommandPalette open={false} onClose={jest.fn()} role="TENANT_ADMIN" session />,
    );
    expect(container).toBeEmptyDOMElement();
  });

  it("filters commands by keyboard input and runs the active command", () => {
    const onClose = jest.fn();
    renderWithI18n(
      <GlobalCommandPalette open onClose={onClose} role="TENANT_ADMIN" session />,
    );

    const input = screen.getByRole("combobox");
    fireEvent.change(input, { target: { value: "theme" } });
    fireEvent.mouseDown(screen.getByRole("option", { name: /theme/i }));

    expect(mockToggleTheme).toHaveBeenCalledTimes(1);
    expect(onClose).toHaveBeenCalledTimes(1);
  });

  it("navigates to a matching destination", () => {
    renderWithI18n(
      <GlobalCommandPalette open onClose={jest.fn()} role="TENANT_ADMIN" session />,
    );

    fireEvent.change(screen.getByRole("combobox"), { target: { value: "tasks" } });
    fireEvent.keyDown(screen.getByRole("combobox"), { key: "Enter" });
    expect(mockPush).toHaveBeenCalledWith("/tasks");
  });

  it("has no accessibility violations", async () => {
    const { container } = renderWithI18n(
      <GlobalCommandPalette open onClose={jest.fn()} role="TENANT_ADMIN" session />,
    );
    await expectNoA11yViolations(container);
  });
});
