"use client";

import Link from "next/link";
import { useRouter } from "next/navigation";
import type { NavGroup } from "../../lib/navigation";
import { logoutSafely } from "../../lib/auth";
import { useI18n } from "../../lib/locale";
import SidebarNav from "./SidebarNav";

export default function Sidebar({
  groups,
  pathname,
  tenant,
  role,
}: {
  groups: NavGroup[];
  pathname: string;
  tenant: string | null;
  role: string | null;
}) {
  const router = useRouter();
  const { t } = useI18n();

  return (
    <aside className="awap-sidebar" aria-label={t("shell.sidebarLabel")} data-testid="sidebar">
      <Link href="/dashboard" className="awap-brand awap-nav-link inline-flex items-center">
        {/* eslint-disable-next-line @next/next/no-img-element -- CSP blocks next/image inline styles. */}
        <img
          src="/awap-logo.png"
          alt="AWAP"
          width={32}
          height={32}
          className="h-8 w-8 rounded-md"
        />
      </Link>
      <SidebarNav groups={groups} pathname={pathname} />
      <div className="awap-form">
        <button
          type="button"
          className="awap-button justify-start"
          onClick={() => router.push("/select-tenant")}
        >
          <span className="awap-truncate" title={tenant ?? undefined}>
            {t("shell.tenant", { tenant: tenant ?? t("shell.selectTenant") })}
          </span>
        </button>
        {tenant && !role ? (
          <p className="text-xs awap-muted" data-testid="role-unavailable" aria-live="polite">
            {t("shell.roleUnavailable")}
          </p>
        ) : (
          <p className="text-xs awap-muted" data-testid="sidebar-role">
            {t("shell.role", { role: role ?? t("shell.roleUnknown") })}
          </p>
        )}
        <button type="button" className="awap-button" onClick={() => logoutSafely()}>
          {t("shell.logout")}
        </button>
      </div>
    </aside>
  );
}
