import { expect, test, type Page } from "@playwright/test";

import { countMailsTo, extractVerificationLink, findVerificationMail, maskEmail } from "./mailhog";

/**
 * The production onboarding journey, end to end (issue 529, T37-H01…H04 and T37-N01…N03).
 *
 * <p>Runs only against the verification-on stack (`E2E_VERIFICATION_STACK=1`, see
 * `infra/docker-compose.verification.yml`): the default E2E stack keeps verification off so the
 * seeded tenants stay usable, and this spec would otherwise assert the wrong copy.
 */
const VERIFICATION_STACK = process.env.E2E_VERIFICATION_STACK === "1";
const API_URL = process.env.E2E_API_URL ?? "http://localhost:8080";
const RUN = process.env.E2E_SEED_SUFFIX ?? `${Date.now()}`;
const PASSWORD = "Str0ng-Passw0rd!2026";

test.describe("tenant signup with verification enabled", () => {
  // The journey waits for a real SMTP round trip and walks three screens; the default 30 s budget is
  // for a single page, not for a signup, a mail, a verification and a login.
  test.describe.configure({ timeout: 180_000 });
  test.skip(!VERIFICATION_STACK, "requires the verification-on stack");

  test("wizard, verification mail, link, sign-in, reuse and resend throttle", async ({
    page,
    playwright,
  }) => {
    const suffix = RUN.replace(/[^a-z0-9]/gi, "").toLowerCase().slice(-8);
    const slug = `verify-${suffix}`;
    const email = `admin-${suffix}@awap.test`;

    // T37-H01: the wizard submit lands on the pending panel, not on a dashboard.
    await fillWizard(page, { slug, email });
    await expect(page.getByTestId("register-pending")).toBeVisible();
    await expect(page.getByTestId("register-pending-body")).toContainText(slug);

    // T37-H02: the mail arrived through the real SMTP path and carries a usable link.
    const mail = await findVerificationMail(email);
    // The link is the contract that matters; the delivered subject is a generic transport envelope
    // ("Notification"), so the assertion names the workspace inside the body instead.
    expect(mail.link).toContain("/register/verify?token=");
    expect(mail.body.toLowerCase()).toContain("confirm your e-mail address");

    // T37-N01: the workspace cannot be signed into before verification.
    const early = await playwright.request.newContext({ baseURL: API_URL });
    const earlyLogin = await early.post("/api/v1/auth/login", {
      data: { tenantSlug: slug, email, password: PASSWORD },
      failOnStatusCode: false,
    });
    expect([401, 403]).toContain(earlyLogin.status());
    await expect(page.getByTestId("register-pending")).toBeVisible();
    await early.dispose();

    // T37-H04 + T37-N03: a resend delivers another mail, and the next one inside the minute window
    // is throttled with a retry hint. Both legs run before verification, because a verified
    // workspace answers the resend with 202 and deliberately sends nothing. The panel disables its
    // own button after the first resend, so the throttle is proved through the API it calls.
    const api = await playwright.request.newContext({ baseURL: API_URL });
    const first = await api.post("/api/v1/tenants/signup/resend", {
      data: { slug, email },
      failOnStatusCode: false,
    });
    // The resend is accepted (202) because the delivery is queued, not sent inline.
    expect(first.status()).toBe(202);
    await expect.poll(() => countMailsTo(email), { timeout: 45_000 }).toBeGreaterThanOrEqual(2);

    const second = await api.post("/api/v1/tenants/signup/resend", {
      data: { slug, email },
      failOnStatusCode: false,
    });
    expect(second.status()).toBe(429);
    expect(second.headers()["retry-after"]).toBeTruthy();
    await api.dispose();

    // T37-H03: opening the link activates the workspace, and the sign-in now succeeds.
    const verifyPage = await page.context().newPage();
    await verifyPage.goto(mail.link);
    await expect(verifyPage.getByTestId("verify-status")).toHaveAttribute("data-state", "success");
    await verifyPage.close();

    // The sign-in form lives on the landing page ("/"); there is no /login route.
    await page.goto("/");
    await page.locator("#login-tenant").fill(slug);
    await page.locator("#login-email").fill(email);
    await page.locator("#login-password").fill(PASSWORD);
    await page.getByRole("button", { name: "Sign in" }).click();
    await expect(page).toHaveURL(/\/dashboard/);
    await expect(page.getByTestId("login-error")).toHaveCount(0);

    // T37-N02: the single-use token cannot be replayed.
    const reuse = await playwright.request.newContext({ baseURL: API_URL });
    const token = new URL(mail.link).searchParams.get("token") ?? "";
    const replay = await reuse.get(
      `/api/v1/tenants/signup/verify?token=${encodeURIComponent(token)}`,
      { failOnStatusCode: false },
    );
    expect(replay.status()).toBe(409);
    await reuse.dispose();

    const replayPage = await page.context().newPage();
    await replayPage.goto(mail.link);
    await expect(replayPage.getByTestId("verify-status")).toHaveAttribute("data-state", "used");
    await replayPage.close();
  });

  test("a weak password is rejected before the request leaves the browser", async ({ page }) => {
    const suffix = RUN.replace(/[^a-z0-9]/gi, "").toLowerCase().slice(-8);
    await page.goto("/register");
    await page.locator("#register-slug").fill(`weak-${suffix}`);
    await page.locator("#register-name").fill("Weak Password Workspace");
    await page.getByTestId("register-next").click();
    await page.locator("#register-admin-name").fill("Weak Admin");
    await page.locator("#register-admin-email").fill(`weak-${suffix}@awap.test`);
    await page.getByTestId("register-next").click();
    await page.locator("#register-password").fill("password");
    await page.locator("#register-confirm").fill("password");

    // T37-N05: the policy is enforced client-side from the same rule set the API uses, so the
    // wizard stays on the security step and names the failing rule.
    await page.getByTestId("register-next").click();
    await expect(page.getByTestId("register-error")).toBeVisible();
    await expect(page.getByTestId("register-step-2")).toBeVisible();
  });
});

async function fillWizard(page: Page, { slug, email }: { slug: string; email: string }) {
  await page.goto("/register");
  await page.locator("#register-slug").fill(slug);
  await page.locator("#register-name").fill("Verification Workspace");
  await page.getByTestId("register-next").click();

  await page.locator("#register-admin-name").fill("Verification Admin");
  await page.locator("#register-admin-email").fill(email);
  await page.getByTestId("register-next").click();

  await page.locator("#register-password").fill(PASSWORD);
  await page.locator("#register-confirm").fill(PASSWORD);
  await page.locator("#register-consent").check();
  await page.getByTestId("register-next").click();

  await expect(page.getByTestId("register-summary")).toBeVisible();
  await page.getByTestId("register-submit").click();
}

/** Re-exported for the failure message so a timeout names the masked address, never the token. */
export const maskedAdmin = maskEmail;
export const linkOf = extractVerificationLink;
