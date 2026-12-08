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
});
