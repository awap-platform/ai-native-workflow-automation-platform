"use client";

import { useEffect, useRef, useState } from "react";
import {
  ApiError,
  getSsoProviders,
  ssoNavigation,
  ssoStartUrl,
  type SsoProviderOption,
} from "../../lib/api";
import { useI18n } from "../../lib/locale";
import { Button } from "../ui/button";

interface DiscoveryResult {
  key: string;
  failed: boolean;
  providers: SsoProviderOption[];
}

/**
 * Public SSO entry points for the sign-in page.
 *
 * <p>Discovery runs whenever the tenant slug changes: the previous request is aborted and a
 * generation token drops any late response. Unknown tenants, empty lists and unreadable bodies
 * all render the same neutral state; only a transport or server failure offers a retry.
 */
export default function SsoProviderSection({ tenantSlug }: { tenantSlug: string }) {
  const { t } = useI18n();
  const [result, setResult] = useState<DiscoveryResult | null>(null);
  const [attempt, setAttempt] = useState(0);
  const [navigatingId, setNavigatingId] = useState<string | null>(null);
  const generationRef = useRef(0);
  const navigatingRef = useRef(false);

  const slug = tenantSlug.trim();
  const key = `${slug}:${attempt}`;

  useEffect(() => {
    if (!slug) {
      return;
    }
    const requestKey = `${slug}:${attempt}`;
    const generation = generationRef.current + 1;
    generationRef.current = generation;
    const controller = new AbortController();
    getSsoProviders(slug, controller.signal)
      .then((providers) => {
        if (controller.signal.aborted || generationRef.current !== generation) {
          return;
        }
        setResult({ key: requestKey, failed: false, providers });
      })
      .catch((error: unknown) => {
        if (controller.signal.aborted || generationRef.current !== generation) {
          return;
        }
        const unknownTenant = error instanceof ApiError && error.status === 404;
        setResult({ key: requestKey, failed: !unknownTenant, providers: [] });
      });
    return () => controller.abort();
  }, [slug, attempt]);

  function handleProviderClick(provider: SsoProviderOption) {
    if (navigatingRef.current) {
      return;
    }
    navigatingRef.current = true;
    setNavigatingId(provider.id);
    ssoNavigation.assign(ssoStartUrl(slug, provider.id));
  }

  if (!slug) {
    return null;
  }

  const current = result !== null && result.key === key ? result : null;

  if (current === null) {
    return (
      <p
        role="status"
        aria-live="polite"
        data-testid="sso-loading"
        className="mt-4 text-xs awap-muted"
      >
        {t("auth.ssoLoading")}
      </p>
    );
  }

  if (current.failed) {
    return (
      <div
        role="status"
        aria-live="polite"
        data-testid="sso-error"
        className="mt-4 flex items-center gap-2 text-xs awap-muted"
      >
        <span>{t("auth.ssoError")}</span>
        <Button type="button" variant="outline" size="sm" onClick={() => setAttempt((value) => value + 1)}>
          {t("auth.ssoRetry")}
        </Button>
      </div>
    );
  }

  if (current.providers.length === 0) {
    return (
      <p className="mt-4 text-xs awap-muted" data-testid="sso-empty">
        {t("auth.ssoEmpty")}
      </p>
    );
  }

  return (
    <section className="mt-4 grid gap-2" aria-labelledby="sso-heading" data-testid="sso-section">
      <h2 id="sso-heading" className="text-sm font-medium">
        {t("auth.ssoSection")}
      </h2>
      <div className="grid grid-cols-1 gap-2 sm:grid-cols-2">
        {current.providers.map((provider) => (
          <Button
            key={provider.id}
            type="button"
            variant="outline"
            className="w-full"
            disabled={navigatingId === provider.id}
            onClick={() => handleProviderClick(provider)}
            data-testid={`sso-provider-${provider.id}`}
            data-protocol={provider.protocol}
          >
            <span className="truncate">{t("auth.ssoContinue", { name: provider.displayName })}</span>
            <span className="text-xs awap-muted">{provider.protocol}</span>
          </Button>
        ))}
      </div>
    </section>
  );
}
