import { fireEvent, render, screen } from "@testing-library/react";

import { LocaleProvider } from "../../../lib/locale";
import RegisterPendingPanel from "../RegisterPendingPanel";

function renderPanel(
  overrides: Partial<React.ComponentProps<typeof RegisterPendingPanel>> = {},
  locale: "en" | "tr" = "en",
) {
  const onResend = jest.fn();
  render(
    <LocaleProvider initialLocale={locale}>
      <RegisterPendingPanel
        slug="acme"
        email="admin@acme.test"
        resendState="idle"
        onResend={onResend}
        {...overrides}
      />
    </LocaleProvider>,
  );
  return { onResend };
}

describe("RegisterPendingPanel", () => {
  it("renders the English panel and interpolates the workspace and the address", () => {
    renderPanel();

    expect(screen.getByTestId("register-pending")).toBeInTheDocument();
    expect(screen.getByRole("heading", { name: "Check your inbox" })).toBeInTheDocument();
    expect(screen.getByTestId("register-pending-body")).toHaveTextContent(
      "We created acme but it stays inactive until admin@acme.test is verified.",
    );
    expect(screen.getByTestId("register-pending-body")).not.toHaveTextContent("{slug}");
    expect(screen.getByTestId("register-pending-hint")).toBeInTheDocument();
    expect(screen.getByTestId("register-resend")).toHaveTextContent("Resend the e-mail");
  });

  it("renders the Turkish panel from the locale catalog", () => {
    renderPanel({}, "tr");

    expect(screen.getByRole("heading", { name: "Gelen kutunuzu kontrol edin" })).toBeInTheDocument();
    expect(screen.getByTestId("register-pending-body")).toHaveTextContent("acme");
    expect(screen.getByTestId("register-pending-body")).toHaveTextContent("admin@acme.test");
    expect(screen.getByTestId("register-resend")).toHaveTextContent("E-postayı yeniden gönder");
  });

  it("disables the button and confirms the resend once the mail went out", () => {
    renderPanel({ resendState: "sent" });

    const button = screen.getByTestId("register-resend");
    expect(button).toBeDisabled();
    expect(button).toHaveTextContent("Verification e-mail sent");
    expect(screen.queryByTestId("register-resend-error")).not.toBeInTheDocument();
  });

  it("disables the button while the request is in flight", () => {
    renderPanel({ resendState: "sending" });

    expect(screen.getByTestId("register-resend")).toBeDisabled();
  });

  it("shows the translated error in an alert when the resend fails", () => {
    renderPanel({ resendState: "error" }, "tr");

    const alert = screen.getByRole("alert");
    expect(alert).toHaveTextContent("E-posta henüz gönderilemedi. Bir dakika sonra tekrar deneyin.");
    expect(screen.getByTestId("register-resend")).not.toBeDisabled();
  });

  it("calls the resend handler", () => {
    const { onResend } = renderPanel();

    fireEvent.click(screen.getByTestId("register-resend"));

    expect(onResend).toHaveBeenCalledTimes(1);
  });
});
