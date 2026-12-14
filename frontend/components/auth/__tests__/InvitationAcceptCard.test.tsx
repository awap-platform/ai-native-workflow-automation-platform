import { act, fireEvent, render, screen } from "@testing-library/react";
import { ApiError } from "../../../lib/api";
import InvitationAcceptCard from "../InvitationAcceptCard";

const replace = jest.fn();
const refresh = jest.fn();
let token = "invite-token";

jest.mock("next/navigation", () => ({
  useRouter: () => ({ replace, refresh }),
  useSearchParams: () => new URLSearchParams(token ? `token=${token}` : ""),
}));

const acceptInvitation = jest.fn();
jest.mock("../../../lib/api", () => {
  const actual = jest.requireActual("../../../lib/api");
  return {
    ...actual,
    acceptInvitation: (...args: unknown[]) => acceptInvitation(...args),
  };
});

const STRONG_PASSWORD = "Str0ng-Passw0rd!2026";

async function fillAndSubmit() {
  fireEvent.change(screen.getByLabelText(/full name/i), { target: { value: "Ada Lovelace" } });
  fireEvent.change(screen.getByLabelText(/^password$/i), {
    target: { value: STRONG_PASSWORD },
  });
  fireEvent.change(screen.getByLabelText(/confirm password/i), {
    target: { value: STRONG_PASSWORD },
  });
  await act(async () => {
    fireEvent.click(screen.getByRole("button", { name: /accept/i }));
  });
}

beforeEach(() => {
  jest.clearAllMocks();
  token = "invite-token";
});

describe("InvitationAcceptCard", () => {
  it("shows a server field error under the password field", async () => {
    acceptInvitation.mockRejectedValue(
      new ApiError(400, "1 field is invalid.", undefined, undefined, [
        {
          field: "password",
          message: "password must be at least 16 characters",
          code: "Size",
        },
      ]),
    );
    render(<InvitationAcceptCard />);

    await fillAndSubmit();

    const message = await screen.findByText("password must be at least 16 characters");
    expect(message.closest("#invitation-password-error")).not.toBeNull();
    expect(screen.queryByTestId("invitation-error")).not.toBeInTheDocument();
  });

  it("falls back to the generic error when the problem carries no field errors", async () => {
    acceptInvitation.mockRejectedValue(new ApiError(500, "boom"));
    render(<InvitationAcceptCard />);

    await fillAndSubmit();

    expect(await screen.findByTestId("invitation-error")).toHaveTextContent("boom");
  });

  it("reports a missing token without calling the API", () => {
    token = "";
    render(<InvitationAcceptCard />);

    expect(screen.getByTestId("invitation-missing-token")).toBeInTheDocument();
    expect(acceptInvitation).not.toHaveBeenCalled();
  });

  it("accepts the invitation and routes to the tenant", async () => {
    acceptInvitation.mockResolvedValue({ slug: "acme" });
    render(<InvitationAcceptCard />);

    await fillAndSubmit();

    expect(acceptInvitation).toHaveBeenCalledWith("invite-token", {
      fullName: "Ada Lovelace",
      password: STRONG_PASSWORD,
    });
    expect(replace).toHaveBeenCalledWith("/?invited=1&tenant=acme");
    expect(refresh).toHaveBeenCalled();
  });

  it("validates the name, password strength and confirmation before calling the API", async () => {
    render(<InvitationAcceptCard />);
    fireEvent.change(screen.getByLabelText(/full name/i), { target: { value: "A" } });
    await act(async () => {
      fireEvent.click(screen.getByRole("button", { name: /accept/i }));
    });
    expect(screen.getByTestId("invitation-error")).toHaveTextContent(
      "Full name must be 2-120 characters.",
    );

    fireEvent.change(screen.getByLabelText(/full name/i), { target: { value: "Ada Lovelace" } });
    fireEvent.change(screen.getByLabelText(/^password$/i), { target: { value: "short" } });
    fireEvent.change(screen.getByLabelText(/confirm password/i), { target: { value: "short" } });
    await act(async () => {
      fireEvent.click(screen.getByRole("button", { name: /accept/i }));
    });
    expect(screen.getByTestId("invitation-error")).toHaveTextContent(
      /Password requirement missing/,
    );

    fireEvent.change(screen.getByLabelText(/^password$/i), {
      target: { value: STRONG_PASSWORD },
    });
    fireEvent.change(screen.getByLabelText(/confirm password/i), {
      target: { value: `${STRONG_PASSWORD}-other` },
    });
    await act(async () => {
      fireEvent.click(screen.getByRole("button", { name: /accept/i }));
    });
    expect(screen.getByTestId("invitation-error")).toHaveTextContent("Passwords do not match.");
    expect(acceptInvitation).not.toHaveBeenCalled();
  });

  it("accepts as an existing account without sending a new password", async () => {
    acceptInvitation.mockResolvedValue({ slug: "acme" });
    render(<InvitationAcceptCard />);

    fireEvent.click(screen.getByLabelText(/already have an account/i));
    expect(screen.getByText("You will join with the existing account in this browser.")).toBeInTheDocument();
    await act(async () => {
      fireEvent.click(screen.getByRole("button", { name: /accept/i }));
    });

    expect(acceptInvitation).toHaveBeenCalledWith("invite-token", {});
  });

  it("toggles password visibility and reports caps lock on the password field", async () => {
    render(<InvitationAcceptCard />);

    const password = screen.getByLabelText(/^password$/i);
    expect(password).toHaveAttribute("type", "password");
    fireEvent.click(screen.getByRole("button", { name: /show password/i }));
    expect(screen.getByRole("button", { name: /hide password/i })).toHaveAttribute(
      "aria-pressed",
      "true",
    );
    expect(password).toHaveAttribute("type", "text");

    const event = new KeyboardEvent("keydown", { key: "CapsLock", bubbles: true });
    Object.defineProperty(event, "getModifierState", { value: () => true });
    await act(async () => {
      password.dispatchEvent(event);
    });
    expect(screen.getByRole("status")).toHaveTextContent(/caps lock/i);
  });

  it("maps rate-limit, expired, password-required and invalid-link failures", async () => {
    render(<InvitationAcceptCard />);

    acceptInvitation.mockRejectedValueOnce(new ApiError(429, "slow", undefined, 30));
    await fillAndSubmit();
    expect(await screen.findByTestId("invitation-error")).toHaveTextContent(
      "Too many attempts. Try again in 30s.",
    );

    acceptInvitation.mockRejectedValueOnce(new ApiError(409, "gone"));
    await act(async () => {
      fireEvent.click(screen.getByRole("button", { name: /accept/i }));
    });
    expect(screen.getByTestId("invitation-error")).toHaveTextContent(
      "This invitation is no longer valid.",
    );

    acceptInvitation.mockRejectedValueOnce(new ApiError(400, "Password is required"));
    await act(async () => {
      fireEvent.click(screen.getByRole("button", { name: /accept/i }));
    });
    expect(screen.getByTestId("invitation-error")).toHaveTextContent(
      "A password is required for a new account.",
    );

    acceptInvitation.mockRejectedValueOnce(new ApiError(400, "token invalid"));
    await act(async () => {
      fireEvent.click(screen.getByRole("button", { name: /accept/i }));
    });
    expect(screen.getByTestId("invitation-error")).toHaveTextContent(
      "This invitation link is invalid.",
    );
  });

  it("shows mapped field errors for the name and ignores unknown fields", async () => {
    acceptInvitation.mockRejectedValue(
      new ApiError(400, "invalid", undefined, undefined, [
        { field: "invite.fullName", message: "name is too short", code: "Size" },
        { field: "unknownField", message: "ignored", code: "Other" },
      ]),
    );
    render(<InvitationAcceptCard />);

    await fillAndSubmit();

    expect(await screen.findByText("name is too short")).toBeInTheDocument();
    expect(screen.queryByTestId("invitation-error")).not.toBeInTheDocument();
  });

  it("falls back to the generic error for a non-API failure and ignores a job without fields", async () => {
    acceptInvitation.mockRejectedValue(new Error("network down"));
    render(<InvitationAcceptCard />);
    await fillAndSubmit();
    expect(await screen.findByTestId("invitation-error")).toHaveTextContent(
      "The invitation could not be accepted. Please try again.",
    );
  });

  it("ignores a second submission while the first is in flight", async () => {
    let resolveInvite: (value: { slug: string }) => void = () => {};
    acceptInvitation.mockImplementation(
      () => new Promise((resolve) => { resolveInvite = resolve; }),
    );
    render(<InvitationAcceptCard />);
    fireEvent.change(screen.getByLabelText(/full name/i), { target: { value: "Ada Lovelace" } });
    fireEvent.change(screen.getByLabelText(/^password$/i), { target: { value: STRONG_PASSWORD } });
    fireEvent.change(screen.getByLabelText(/confirm password/i), {
      target: { value: STRONG_PASSWORD },
    });
    await act(async () => {
      fireEvent.click(screen.getByRole("button", { name: /accept/i }));
    });
    expect(screen.getByRole("button", { name: /accepting/i })).toBeDisabled();
    await act(async () => {
      resolveInvite({ slug: "acme" });
    });
  });
});
