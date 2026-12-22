"use client";

import { useState } from "react";
import type { IncidentSummaryDto } from "../../lib/api";
import { formatUtcDateTime } from "../../lib/format";
import { useActiveRole } from "../../lib/hooks/useActiveRole";
import {
  useIncident,
  useIncidentAction,
  useIncidents,
  type IncidentActionKind,
} from "../../lib/hooks/useIncidents";
import { Button } from "../ui/button";
import { EmptyState, ErrorState, LoadingState } from "../ui/QueryState";
import { ForbiddenState } from "../ui/states";

/** Roles that can read and transition incidents on the backend. */
export const INCIDENT_ADMIN_ROLES = ["TENANT_ADMIN", "SYSTEM_ADMIN", "ADMIN", "SYS_ADMIN"];

function severityClass(severity: string): string {
  if (severity === "SEV1") {
    return "awap-badge awap-alert-danger";
  }
  if (severity === "SEV2") {
    return "awap-badge awap-badge-warning";
  }
  return "awap-badge";
}

function errorMessage(error: unknown): string {
  return error instanceof Error && error.message
    ? error.message
    : "The incident request failed. No change was made.";
}

export default function IncidentAdmin() {
  const role = useActiveRole();
  const allowed = role !== null && INCIDENT_ADMIN_ROLES.includes(role);
  const incidents = useIncidents(allowed);
  const [selectedId, setSelectedId] = useState<string | null>(null);
  const detail = useIncident(selectedId, allowed);
  const action = useIncidentAction();
  const [actionError, setActionError] = useState<unknown>(null);

  async function runAction(kind: IncidentActionKind, id: string): Promise<void> {
    setActionError(null);
    try {
      await action.mutateAsync({ id, kind });
      setSelectedId(id);
    } catch (error) {
      setActionError(error);
    }
  }

  if (!allowed) {
    return (
      <ForbiddenState message="Only a tenant administrator can manage incidents." />
    );
  }

  if (incidents.isLoading) {
    return <LoadingState label="Loading incidents…" />;
  }
  if (incidents.isError) {
    return (
      <ErrorState
        error={incidents.error}
        message="Failed to load incidents."
        forbiddenMessage="Only a tenant administrator can read incidents."
        onRetry={() => {
          void incidents.refetch();
        }}
      />
    );
  }
  const list: IncidentSummaryDto[] = incidents.data ?? [];

  return (
    <div className="awap-page">
      <h1 className="awap-page-title">Incidents</h1>
      <p className="awap-muted">
        Sev1, Sev2 and Sev3 incidents with response and resolution deadlines, the append-only
        timeline and status transitions.
      </p>

      {actionError ? (
        <p role="alert" className="awap-alert awap-alert-danger" data-testid="incident-action-error">
          {errorMessage(actionError)}
        </p>
      ) : null}

      {list.length === 0 ? (
        <EmptyState message="No incidents have been opened for this tenant." testId="incident-empty" />
      ) : (
        <div className="awap-table-wrap">
          <table className="awap-table" data-testid="incident-table">
            <caption className="sr-only">Tenant incidents</caption>
            <thead>
              <tr>
                <th scope="col">Title</th>
                <th scope="col">Severity</th>
                <th scope="col">Status</th>
                <th scope="col">Response due</th>
                <th scope="col">Resolution due</th>
                <th scope="col">Actions</th>
              </tr>
            </thead>
            <tbody>
              {list.map((incident) => (
                <tr key={incident.id} data-testid={`incident-row-${incident.id}`}>
                  <td>{incident.title}</td>
                  <td>
                    <span
                      className={severityClass(incident.severity)}
                      data-testid={`incident-severity-${incident.id}`}
                    >
                      {incident.severity}
                    </span>
                  </td>
                  <td data-testid={`incident-status-${incident.id}`}>{incident.status}</td>
                  <td data-testid={`incident-response-due-${incident.id}`}>
                    {formatUtcDateTime(incident.responseDueAt)}
                  </td>
                  <td data-testid={`incident-resolution-due-${incident.id}`}>
                    {formatUtcDateTime(incident.resolutionDueAt)}
                  </td>
                  <td>
                    <div className="flex flex-wrap gap-2">
                      <Button
                        type="button"
                        variant="outline"
                        size="sm"
                        data-testid={`incident-view-${incident.id}`}
                        onClick={() => setSelectedId(incident.id)}
                      >
                        View
                      </Button>
                      {incident.status === "OPEN" ? (
                        <Button
                          type="button"
                          variant="outline"
                          size="sm"
                          data-testid={`incident-ack-${incident.id}`}
                          onClick={() => {
                            void runAction("acknowledge", incident.id);
                          }}
                        >
                          Acknowledge
                        </Button>
                      ) : null}
                      {incident.status === "OPEN" || incident.status === "ACKNOWLEDGED" ? (
                        <Button
                          type="button"
                          variant="outline"
                          size="sm"
                          data-testid={`incident-resolve-${incident.id}`}
                          onClick={() => {
                            void runAction("resolve", incident.id);
                          }}
                        >
                          Resolve
                        </Button>
                      ) : null}
                      {incident.status === "RESOLVED" ? (
                        <Button
                          type="button"
                          variant="outline"
                          size="sm"
                          data-testid={`incident-close-${incident.id}`}
                          onClick={() => {
                            void runAction("close", incident.id);
                          }}
                        >
                          Close
                        </Button>
                      ) : null}
                    </div>
                  </td>
                </tr>
              ))}
            </tbody>
          </table>
        </div>
      )}

      {selectedId ? (
        <section
          className="awap-card mt-6"
          aria-label="Incident detail"
          data-testid="incident-detail"
        >
          {detail.isLoading ? (
            <p data-testid="incident-detail-loading">Loading incident timeline…</p>
          ) : null}
          {detail.isError ? (
            <ErrorState
              error={detail.error}
              message="Failed to load the incident timeline."
              onRetry={() => {
                void detail.refetch();
              }}
            />
          ) : null}
          {detail.data ? (
            <>
              <h2 className="awap-section-title">{detail.data.incident.title}</h2>
              <p>
                <span
                  className={severityClass(detail.data.incident.severity)}
                  data-testid="incident-detail-severity"
                >
                  {detail.data.incident.severity}
                </span>{" "}
                <span data-testid="incident-detail-status">
                  {detail.data.incident.status}
                </span>
              </p>
              <p>
                Response due:{" "}
                <time dateTime={detail.data.incident.responseDueAt}>
                  {formatUtcDateTime(detail.data.incident.responseDueAt)}
                </time>
              </p>
              <p>
                Resolution due:{" "}
                <time dateTime={detail.data.incident.resolutionDueAt}>
                  {formatUtcDateTime(detail.data.incident.resolutionDueAt)}
                </time>
              </p>
              <ol data-testid="incident-timeline" className="mt-3 space-y-1">
                {detail.data.timeline.map((event) => (
                  <li key={event.id} data-testid={`incident-event-${event.id}`}>
                    <span className="font-medium">{event.eventType}</span>
                    {event.detail ? (
                      <span className="awap-muted"> {event.detail}</span>
                    ) : null}{" "}
                    <span className="awap-muted">{formatUtcDateTime(event.occurredAt)}</span>
                  </li>
                ))}
              </ol>
            </>
          ) : null}
        </section>
      ) : null}
    </div>
  );
}
