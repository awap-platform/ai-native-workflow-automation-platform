"use client";

import { useState } from "react";
import type { NotificationPreferenceEntryDto } from "../../lib/api";
import { useActiveRole } from "../../lib/hooks/useActiveRole";
import {
  useNotificationPreferences,
  useUpdateNotificationPreferences,
} from "../../lib/hooks/useNotificationPreferences";
import { Button } from "../ui/button";
import { ErrorState, LoadingState } from "../ui/QueryState";

const ADMIN_ROLES = ["TENANT_ADMIN", "SYSTEM_ADMIN"];
const CATEGORIES = ["SECURITY", "SLA", "TASK", "WORKFLOW", "SYSTEM"];
const CHANNELS = ["EMAIL", "SMS", "PUSH", "WEB", "WEBHOOK", "SLACK", "TEAMS"];

function key(category: string, channel: string): string {
  return `${category}:${channel}`;
}

export default function NotificationSettings() {
  const role = useActiveRole();
  const allowed = role !== null && ADMIN_ROLES.includes(role);
  const preferences = useNotificationPreferences(allowed);
  const [edited, setEdited] = useState<Record<string, boolean>>({});
  const [error, setError] = useState<string | null>(null);
  const save = useUpdateNotificationPreferences();

  if (!allowed) {
    return (
      <section data-testid="notification-settings-readonly" className="awap-page">
        <h1 className="awap-page-title">Notification settings</h1>
        <p>Only a tenant administrator can change notification channel preferences.</p>
      </section>
    );
  }

  if (preferences.isLoading) {
    return <LoadingState label="Loading notification preferences..." />;
  }
  if (preferences.isError) {
    return (
      <ErrorState
        error={preferences.error}
        message="Failed to load notification preferences."
        onRetry={() => void preferences.refetch()}
      />
    );
  }

  const defaults = new Set(
    (preferences.data?.defaults ?? []).map((entry) => key(entry.category, entry.channel)),
  );
  const initial: Record<string, boolean> = {};
  for (const category of CATEGORIES) {
    for (const channel of CHANNELS) {
      initial[key(category, channel)] = false;
    }
  }
  for (const entry of preferences.data?.defaults ?? []) {
    initial[key(entry.category, entry.channel)] = entry.enabled;
  }
  for (const entry of preferences.data?.preferences ?? []) {
    initial[key(entry.category, entry.channel)] = entry.enabled;
  }
  function current(id: string): boolean {
    return id in edited ? Boolean(edited[id]) : Boolean(initial[id]);
  }

  async function submit(): Promise<void> {
    setError(null);
    const entries: NotificationPreferenceEntryDto[] = [];
    for (const category of CATEGORIES) {
      for (const channel of CHANNELS) {
        entries.push({ category, channel, enabled: current(key(category, channel)) });
      }
    }
    try {
      await save.mutateAsync(entries);
      setEdited({});
    } catch (cause) {
      setError(cause instanceof Error && cause.message ? cause.message : "Save failed.");
    }
  }

  return (
    <section className="awap-page" data-testid="notification-settings">
      <h1 className="awap-page-title">Notification settings</h1>
      {error ? (
        <p role="alert" data-testid="notification-settings-error">
          {error}
        </p>
      ) : null}
      <table>
        <thead>
          <tr>
            <th>Category</th>
            {CHANNELS.map((channel) => (
              <th key={channel}>{channel}</th>
            ))}
          </tr>
        </thead>
        <tbody>
          {CATEGORIES.map((category) => (
            <tr key={category}>
              <td>
                {category}
                {category === "SECURITY" ? " (Mandatory)" : ""}
              </td>
              {CHANNELS.map((channel) => {
                const id = key(category, channel);
                return (
                  <td key={channel}>
                    <label>
                      <input
                        type="checkbox"
                        aria-label={id}
                        data-testid={`toggle-${category}-${channel}`}
                        checked={current(id)}
                        disabled={category === "SECURITY"}
                        onChange={(event) =>
                          setEdited((previous) => ({
                            ...previous,
                            [id]: event.target.checked,
                          }))
                        }
                      />
                      {defaults.has(id) ? <span data-testid={`default-${category}-${channel}`}>default</span> : null}
                    </label>
                  </td>
                );
              })}
            </tr>
          ))}
        </tbody>
      </table>
      <Button onClick={() => void submit()} disabled={save.isPending}>
        Save preferences
      </Button>
    </section>
  );
}
