"use client";

import { useState } from "react";
import { ConfirmationPanel } from "../../../../components/admin/ConfirmationPanel";
import { MutationAlert } from "../../../../components/admin/MutationAlert";
import SsoProviderForm from "../../../../components/admin/SsoProviderForm";
import SsoProviderTable from "../../../../components/admin/SsoProviderTable";
import { Button } from "../../../../components/ui/button";
import { EmptyState, ErrorState, LoadingState } from "../../../../components/ui/QueryState";
import { ForbiddenState } from "../../../../components/ui/states";
import type { SsoProviderDto, SsoProviderInput } from "../../../../lib/api";
import { useActiveRole } from "../../../../lib/hooks/useActiveRole";
import {
  useCreateSsoProvider,
  useDeleteSsoProvider,
  useSsoProviders,
  useUpdateSsoProvider,
} from "../../../../lib/hooks/useSsoProviders";
import { togglePayload } from "../../../../lib/ssoProviderForm";

/** Roles granted USER_MANAGE on the backend; any other role sees the forbidden state. */
export const SSO_ADMIN_ROLES = ["TENANT_ADMIN", "SYSTEM_ADMIN", "ADMIN", "SYS_ADMIN"];

type FormTarget = { kind: "new" } | { kind: "edit"; provider: SsoProviderDto } | null;

export default function AdminSsoPage() {
  const role = useActiveRole();
  const allowed = role !== null && SSO_ADMIN_ROLES.includes(role);
  const providers = useSsoProviders(allowed);
  const createProvider = useCreateSsoProvider();
  const updateProvider = useUpdateSsoProvider();
  const deleteProvider = useDeleteSsoProvider();

  const [formTarget, setFormTarget] = useState<FormTarget>(null);
  const [pendingDelete, setPendingDelete] = useState<SsoProviderDto | null>(null);
  const [busyId, setBusyId] = useState<string | null>(null);
  const [status, setStatus] = useState<string | null>(null);
  const [actionError, setActionError] = useState<unknown>(null);

  async function saveProvider(payload: SsoProviderInput): Promise<void> {
    if (formTarget?.kind === "edit") {
      const saved = await updateProvider.mutateAsync({
        providerId: formTarget.provider.id,
        payload,
      });
      setStatus(`Saved ${saved.displayName}.`);
    } else {
      const created = await createProvider.mutateAsync(payload);
      setStatus(`Created ${created.displayName}.`);
    }
    setFormTarget(null);
  }

  async function toggleProvider(provider: SsoProviderDto) {
    if (busyId !== null) {
      return;
    }
    setBusyId(provider.id);
    setActionError(null);
    try {
      const updated = await updateProvider.mutateAsync({
        providerId: provider.id,
        payload: togglePayload(provider),
      });
      setStatus(`${updated.displayName} is now ${updated.enabled ? "enabled" : "disabled"}.`);
    } catch (cause) {
      setActionError(cause);
    } finally {
      setBusyId(null);
    }
  }

  async function confirmDelete() {
    if (pendingDelete === null || busyId !== null) {
      return;
    }
    setBusyId(pendingDelete.id);
    setActionError(null);
    try {
      await deleteProvider.mutateAsync(pendingDelete.id);
      setStatus(`Deleted ${pendingDelete.displayName}.`);
      setPendingDelete(null);
    } catch (cause) {
      setActionError(cause);
    } finally {
      setBusyId(null);
    }
  }

  if (!allowed) {
    return (
      <ForbiddenState message="Only a tenant administrator can manage single sign-on providers." />
    );
  }

  if (providers.isLoading) {
    return <LoadingState label="Loading SSO providers…" />;
  }

  const list = providers.data ?? [];

  if (providers.isError && providers.data === undefined) {
    return (
      <ErrorState
        error={providers.error}
        message="Failed to load SSO providers."
        forbiddenMessage="Only a tenant administrator can manage single sign-on providers."
        onRetry={() => void providers.refetch()}
      />
    );
  }

  return (
    <div className="awap-page">
      <div className="awap-card-header">
        <h1 className="awap-page-title">Single sign-on providers</h1>
        {formTarget === null ? (
          <Button
            type="button"
            data-testid="sso-create-button"
            onClick={() => {
              setStatus(null);
              setFormTarget({ kind: "new" });
            }}
          >
            Add provider
          </Button>
        ) : null}
      </div>
      <p className="awap-muted">
        OIDC and SAML identity providers for this tenant. Changes take effect at the next sign-in
        and every action is audited.
      </p>

      {status ? (
        <p role="status" className="awap-alert awap-alert-success" data-testid="sso-status">
          {status}
        </p>
      ) : null}
      <MutationAlert error={actionError} action="Update the SSO provider" />

      {providers.isError && providers.data !== undefined ? (
        <div role="alert" className="awap-alert awap-alert-danger" data-testid="sso-refresh-error">
          <span>Failed to refresh SSO providers. The last loaded list is shown.</span>
          <Button type="button" variant="outline" size="sm" onClick={() => void providers.refetch()}>
            Retry
          </Button>
        </div>
      ) : null}

      {formTarget !== null ? (
        <SsoProviderForm
          key={formTarget.kind === "edit" ? `edit-${formTarget.provider.id}` : "new"}
          provider={formTarget.kind === "edit" ? formTarget.provider : null}
          onSubmit={saveProvider}
          onCancel={() => setFormTarget(null)}
        />
      ) : null}

      {pendingDelete !== null ? (
        <ConfirmationPanel
          id="sso-delete-confirm"
          title={`Delete ${pendingDelete.displayName}?`}
          description="Members of this tenant will no longer be able to sign in through this provider. The configuration is soft-deleted and retained for audit."
          confirmLabel="Delete provider"
          danger
          busy={busyId === pendingDelete.id}
          onConfirm={() => void confirmDelete()}
          onCancel={() => setPendingDelete(null)}
        />
      ) : null}

      {list.length === 0 ? (
        <EmptyState
          testId="sso-empty"
          message="No SSO provider is configured for this tenant. Add one to offer single sign-on at the sign-in page."
          action={
            formTarget === null ? (
              <Button
                type="button"
                variant="outline"
                data-testid="sso-empty-create"
                onClick={() => setFormTarget({ kind: "new" })}
              >
                Add provider
              </Button>
            ) : null
          }
        />
      ) : (
        <SsoProviderTable
          providers={list}
          busyId={busyId}
          onEdit={(provider) => {
            setStatus(null);
            setFormTarget({ kind: "edit", provider });
          }}
          onToggle={(provider) => void toggleProvider(provider)}
          onDelete={(provider) => {
            setActionError(null);
            setPendingDelete(provider);
          }}
        />
      )}
    </div>
  );
}
