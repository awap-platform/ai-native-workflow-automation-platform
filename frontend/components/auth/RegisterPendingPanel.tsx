"use client";

import { useI18n } from "../../lib/locale";

/** The resend button's state in the pending panel. */
export type ResendState = "idle" | "sending" | "sent" | "error";

interface RegisterPendingPanelProps {
  slug: string;
  email: string;
  resendState: ResendState;
  onResend: () => void;
}

/**
 * "Check your inbox" panel after a public signup (issue 424, translated in issue 530).
 *
 * <p>Every string lives in the locale catalogs under `register.pending.*`; the workspace slug and
 * the e-mail are interpolated parameters, never concatenated, so a translator can move them inside
 * the sentence.
 */
export default function RegisterPendingPanel({
  slug,
  email,
  resendState,
  onResend,
}: RegisterPendingPanelProps) {
  const { t } = useI18n();

  return (
    <section className="awap-card mx-auto w-full max-w-2xl" data-testid="register-pending">
      <header className="grid gap-2">
        <h1 className="awap-auth-title">{t("register.pending.title")}</h1>
        <p className="awap-auth-subtitle" data-testid="register-pending-body">
          {t("register.pending.body", { slug, email })}
        </p>
      </header>
      <div className="grid gap-3 py-4">
        <p className="text-sm" data-testid="register-pending-hint">
          {t("register.pending.hint")}
        </p>
        <button
          type="button"
          className="awap-btn awap-btn-secondary"
          onClick={onResend}
          disabled={resendState === "sending" || resendState === "sent"}
          data-testid="register-resend"
        >
          {resendState === "sent" ? t("register.pending.resent") : t("register.pending.resend")}
        </button>
        {resendState === "error" ? (
          <p role="alert" className="awap-error" data-testid="register-resend-error">
            {t("register.pending.error")}
          </p>
        ) : null}
      </div>
    </section>
  );
}
