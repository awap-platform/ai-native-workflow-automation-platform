/**
 * MailHog client for the signup verification journey (issue 529).
 *
 * <p>The verification link only exists inside the delivered e-mail, so the spec reads it from the
 * local SMTP sink's HTTP API. Two rules keep this helper honest:
 *
 * <ul>
 *   <li>it polls with a bounded budget and a stable recipient filter, never a fixed sleep;
 *   <li>it never prints the raw token — failures name the masked address and the message count.
 * </ul>
 */

export interface VerificationMail {
  subject: string;
  body: string;
  link: string;
}

const DEFAULT_TIMEOUT_MS = 30_000;
const POLL_INTERVAL_MS = 1_000;

/** `admin@acme.test` -> `a***@acme.test`, so a failure log never carries a deliverable address. */
export function maskEmail(email: string): string {
  const [local, domain] = email.split("@");
  if (!domain || !local) {
    return "***";
  }
  return `${local.slice(0, 1)}***@${domain}`;
}

/**
 * Decodes the two transformations MailHog applies to a quoted-printable body: soft line breaks and
 * the `=3D` escape for `=`.
 *
 * <p>It deliberately does **not** decode every `=XX` pair: a verification token is base64url, so a
 * body that contains `token=4af…` would otherwise lose its first bytes (`=4a` is a valid hex pair)
 * and the extracted link would be corrupt.
 */
export function decodeQuotedPrintable(body: string): string {
  return body.replace(/=\r?\n/g, "").replace(/=3D/gi, "=");
}

/** Extracts the `/register/verify?token=…` link from a message body, if it has one. */
export function extractVerificationLink(body: string): string | null {
  const pattern = /(https?:\/\/[^\s"'<>]+\/register\/verify\?token=[A-Za-z0-9_\-%.~]+)/;
  // The raw body first (a 7bit message is untouched), then the quoted-printable form.
  const match = pattern.exec(body) ?? pattern.exec(decodeQuotedPrintable(body));
  return match?.[1] ?? null;
}

function mailhogBase(): string {
  return process.env.E2E_MAILHOG_URL ?? "http://localhost:8025";
}

function timeoutMs(): number {
  const configured = Number(process.env.E2E_MAILHOG_TIMEOUT_MS ?? DEFAULT_TIMEOUT_MS);
  return Number.isFinite(configured) && configured > 0 ? configured : DEFAULT_TIMEOUT_MS;
}

interface MailHogMessage {
  Content?: { Body?: string; Headers?: Record<string, string[]> };
}

/** The newest message addressed to `email` that carries a verification link. */
export async function findVerificationMail(
  email: string,
  timeout: number = timeoutMs(),
): Promise<VerificationMail> {
  const deadline = Date.now() + timeout;
  let lastCount = 0;
  while (Date.now() < deadline) {
    const response = await fetch(
      `${mailhogBase()}/api/v2/search?kind=to&query=${encodeURIComponent(email)}`,
    );
    if (response.ok) {
      const payload = (await response.json()) as { items?: MailHogMessage[] };
      const items = payload.items ?? [];
      lastCount = items.length;
      for (const item of items) {
        const body = item.Content?.Body ?? "";
        const link = extractVerificationLink(body);
        if (link) {
          const subject = item.Content?.Headers?.Subject?.[0] ?? "";
          return { subject, body: decodeQuotedPrintable(body), link };
        }
      }
    }
    await new Promise((resolve) => setTimeout(resolve, POLL_INTERVAL_MS));
  }
  throw new Error(
    `no verification e-mail for ${maskEmail(email)} within ${timeout} ms (messages seen: ${lastCount})`,
  );
}

/** How many messages the sink holds for an address; used to prove a resend delivered a second one. */
export async function countMailsTo(email: string): Promise<number> {
  const response = await fetch(
    `${mailhogBase()}/api/v2/search?kind=to&query=${encodeURIComponent(email)}`,
  );
  if (!response.ok) {
    return 0;
  }
  const payload = (await response.json()) as { items?: MailHogMessage[] };
  return (payload.items ?? []).filter((item) => extractVerificationLink(item.Content?.Body ?? ""))
    .length;
}
