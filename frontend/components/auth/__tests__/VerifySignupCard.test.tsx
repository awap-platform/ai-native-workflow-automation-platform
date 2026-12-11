import { act, render, screen } from "@testing-library/react";

import { ApiError } from "../../../lib/api";
import { LocaleProvider } from "../../../lib/locale";
import VerifySignupCard from "../VerifySignupCard";

const verifyTenantSignup = jest.fn();
let token: string | null = "verify-token";

jest.mock("next/navigation", () => ({
  useSearchParams: () => new URLSearchParams(token ? `token=${token}` : ""),
}));

jest.mock("../../../lib/api/auth", () => ({
  verifyTenantSignup: (...args: unknown[]) => verifyTenantSignup(...args),
}));

async function renderCard(locale: "en" | "tr" = "en") {
  await act(async () => {
    render(
      <LocaleProvider initialLocale={locale}>
        <VerifySignupCard />
      </LocaleProvider>,
    );
  });
}

beforeEach(() => {
  jest.clearAllMocks();
  token = "verify-token";
});

describe("VerifySignupCard", () => {
  it("activates the workspace and offers the sign-in link", async () => {
    verifyTenantSignup.mockResolvedValue({ id: "t1", slug: "acme" });
    await renderCard();

    expect(verifyTenantSignup).toHaveBeenCalledWith("verify-token");
    expect(screen.getByTestId("verify-status")).toHaveTextContent(
      "Your workspace is active. You can sign in now.",
    );
    expect(screen.getByTestId("verify-status")).toHaveAttribute("data-state", "success");
    expect(screen.getByTestId("verify-sign-in")).toHaveAttribute("href", "/login");
  });

  it("maps a reused link to its own notice", async () => {
    verifyTenantSignup.mockRejectedValue(new ApiError(409, "already used"));
    await renderCard();

    expect(screen.getByTestId("verify-status")).toHaveAttribute("data-state", "used");
    expect(screen.getByRole("alert")).toHaveTextContent("This link has already been used.");
    expect(screen.queryByTestId("verify-sign-in")).not.toBeInTheDocument();
  });

  it("maps an expired link to its own notice", async () => {
    verifyTenantSignup.mockRejectedValue(new ApiError(410, "expired"));
    await renderCard();

    expect(screen.getByTestId("verify-status")).toHaveAttribute("data-state", "expired");
  });

  it("maps an unknown token to the invalid notice", async () => {
    verifyTenantSignup.mockRejectedValue(new ApiError(404, "not found"));
    await renderCard();

    expect(screen.getByTestId("verify-status")).toHaveAttribute("data-state", "invalid");
  });

  it("falls back to the generic notice for an unexpected failure", async () => {
    verifyTenantSignup.mockRejectedValue(new ApiError(503, "unavailable"));
    await renderCard();

    expect(screen.getByTestId("verify-status")).toHaveAttribute("data-state", "error");
  });

  it("does not call the API without a token and says the link is invalid", async () => {
    token = null;
    await renderCard();

    expect(verifyTenantSignup).not.toHaveBeenCalled();
    expect(screen.getByTestId("verify-status")).toHaveAttribute("data-state", "invalid");
  });

  it("renders the Turkish copy", async () => {
    verifyTenantSignup.mockResolvedValue({ id: "t1" });
    await renderCard("tr");

    expect(screen.getByTestId("verify-status")).toHaveTextContent(
      "Çalışma alanınız etkin. Şimdi oturum açabilirsiniz.",
    );
    expect(screen.getByTestId("verify-sign-in")).toHaveTextContent("Oturum açmaya git");
  });
});
