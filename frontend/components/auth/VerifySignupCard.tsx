"use client";

import Link from "next/link";
import { useSearchParams } from "next/navigation";
import { useEffect, useRef, useState } from "react";

import { ApiError } from "../../lib/api";
import { verifyTenantSignup } from "../../lib/api/auth";
import { useI18n } from "../../lib/locale";

type VerifyState = "working" | "success" | "invalid" | "used" | "expired" | "error";

/**
 * Target of the signup verification link (issue 424, browser journey in issue 529).
 *
 * <p>The link carries a single-use token in the query string. Opening it activates the tenant, after
 * which the admin can sign in. The API answers `404` for an unknown token, `409` for a reused one and
 * `410` for an expired one; each maps to its own copy so a user is never told to "try again" when the
 * link was simply spent. The token is never rendered or logged.
 */
export default function VerifySignupCard() {
  const searchParams = useSearchParams();
  const { t } = useI18n();
  const token = searchParams.get("token") ?? "";
  const [state, setState] = useState<VerifyState>(token ? "working" : "invalid");
  const requested = useRef(false);

  useEffect(() => {
    if (requested.current || !token) {
      return;
    }
    // React invokes effects twice in development; the token is single-use, so the second call would
    // otherwise turn a success into a "link already used" error.
    requested.current = true;
    verifyTenantSignup(token)
      .then(() => setState("success"))
      .catch((cause: unknown) => {
        if (!(cause instanceof ApiError)) {
          setState("error");
          return;
        }
        if (cause.status === 409) {
          setState("used");
        } else if (cause.status === 410) {
          setState("expired");
        } else if (cause.status === 404) {
          setState("invalid");
        } else {
          setState("error");
        }
      });
  }, [token]);

  const pending = state === "working";

  return (
    <section className="awap-card mx-auto w-full max-w-lg" data-testid="verify-signup">
      <header className="grid gap-2">
        <h1 className="awap-auth-title">{t("verify.title")}</h1>
      </header>
      <div className="grid gap-3 py-4">
        <p
          role={state === "success" ? "status" : pending ? "status" : "alert"}
          aria-live="polite"
          className={state === "success" ? "text-sm" : "awap-error"}
          data-testid="verify-status"
          data-state={state}
        >
          {t(`verify.${state}`)}
        </p>
        {state === "success" ? (
          <Link className="awap-btn awap-btn-primary" href="/login" data-testid="verify-sign-in">
            {t("verify.signIn")}
          </Link>
        ) : null}
      </div>
    </section>
  );
}
