"use client";

import type { SsoProviderDto } from "../../lib/api";
import { formatUtcDateTime } from "../../lib/format";
import { Button } from "../ui/button";

interface SsoProviderTableProps {
  providers: SsoProviderDto[];
  busyId: string | null;
  onEdit: (provider: SsoProviderDto) => void;
  onToggle: (provider: SsoProviderDto) => void;
  onDelete: (provider: SsoProviderDto) => void;
}

/** Tenant SSO providers with enabled state, last update time and row actions. */
export default function SsoProviderTable({
  providers,
  busyId,
  onEdit,
  onToggle,
  onDelete,
}: SsoProviderTableProps) {
  return (
    <div className="awap-table-wrap">
      <table className="awap-table" data-testid="sso-provider-table">
        <caption className="sr-only">Tenant single sign-on providers</caption>
        <thead>
          <tr>
            <th scope="col">Display name</th>
            <th scope="col">Protocol</th>
            <th scope="col">Status</th>
            <th scope="col">Last updated</th>
            <th scope="col">Actions</th>
          </tr>
        </thead>
        <tbody>
          {providers.map((provider) => {
            const busy = busyId === provider.id;
            return (
              <tr key={provider.id} data-testid={`sso-provider-row-${provider.id}`}>
                <td>{provider.displayName}</td>
                <td>{provider.protocol}</td>
                <td data-testid={`sso-provider-state-${provider.id}`}>
                  {provider.enabled ? "Enabled" : "Disabled"}
                </td>
                <td>{formatUtcDateTime(provider.updatedAt)}</td>
                <td>
                  <div className="flex flex-wrap gap-2">
                    <Button
                      type="button"
                      variant="outline"
                      size="sm"
                      disabled={busy}
                      data-testid={`sso-edit-${provider.id}`}
                      onClick={() => onEdit(provider)}
                    >
                      Edit
                    </Button>
                    <Button
                      type="button"
                      variant="outline"
                      size="sm"
                      disabled={busy}
                      data-testid={`sso-toggle-${provider.id}`}
                      onClick={() => onToggle(provider)}
                    >
                      {provider.enabled ? "Disable" : "Enable"}
                    </Button>
                    <Button
                      type="button"
                      variant="outline"
                      size="sm"
                      disabled={busy}
                      data-testid={`sso-delete-${provider.id}`}
                      onClick={() => onDelete(provider)}
                    >
                      Delete
                    </Button>
                  </div>
                </td>
              </tr>
            );
          })}
        </tbody>
      </table>
    </div>
  );
}
