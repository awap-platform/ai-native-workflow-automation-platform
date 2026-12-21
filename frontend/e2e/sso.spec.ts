import { expect, test } from "@playwright/test";

/**
 * Public SSO discovery on the sign-in page (mock mode). The discovery and start endpoints are
 * stubbed at the network layer, so no identity provider or backend is required.
 */
const PROVIDERS = "**/api/v1/auth/sso/acme/providers";
const START = "**/api/v1/auth/sso/acme/providers/*/start";
const PROVIDER_ID = "6f1c2f8e-1a2b-4c3d-9e8f-0a1b2c3d4e5f";

test.describe("sso discovery", () => {
  test("renders configured providers and redirects to the provider start URL on click", async ({
    page,
  }) => {
    await page.route(PROVIDERS, (route) =>
      route.fulfill({
        status: 200,
        contentType: "application/json",
        body: JSON.stringify([
          { id: PROVIDER_ID, protocol: "OIDC", displayName: "Acme SSO" },
        ]),
      }),
    );
    const startRequests: string[] = [];
    await page.route(START, (route) => {
      startRequests.push(route.request().url());
      return route.fulfill({
        status: 200,
        contentType: "text/html",
        body: "<html><body><h1>Identity provider stub</h1></body></html>",
      });
    });

    await page.goto("/?tenant=acme");

    const button = page.getByRole("button", { name: /Continue with Acme SSO/ });
    await expect(button).toBeEnabled();
    await expect(button).toContainText("OIDC");
    await expect(page.getByTestId("login-card")).toBeVisible();

    await button.click();

    await expect(page).toHaveURL(
      new RegExp(`/api/v1/auth/sso/acme/providers/${PROVIDER_ID}/start$`),
    );
    expect(startRequests).toHaveLength(1);
  });

  test("hides the SSO buttons when discovery fails and keeps password login visible", async ({
    page,
  }) => {
    await page.route(PROVIDERS, (route) =>
      route.fulfill({
        status: 500,
        contentType: "application/problem+json",
        body: JSON.stringify({ detail: "Discovery is unavailable." }),
      }),
    );

    await page.goto("/?tenant=acme");

    await expect(page.getByTestId("sso-error")).toBeVisible();
    await expect(page.getByRole("button", { name: /Continue with/ })).toHaveCount(0);
    await expect(page.getByRole("button", { name: "Sign in" })).toBeVisible();
    await expect(page.getByLabel("Password", { exact: true })).toBeVisible();
  });
});
