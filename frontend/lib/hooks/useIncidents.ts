"use client";

import { useMutation, useQuery, useQueryClient } from "@tanstack/react-query";
import {
  acknowledgeIncident,
  closeIncident,
  getIncident,
  listIncidents,
  resolveIncident,
  type IncidentDetailDto,
} from "../api";
import { queryKeys } from "../queryKeys";

/** Tenant incident list; disabled until the caller is confirmed to hold an admin role. */
export function useIncidents(enabled: boolean) {
  return useQuery({
    queryKey: queryKeys.admin.incidents(),
    queryFn: listIncidents,
    enabled,
  });
}

/** One incident with its timeline; fetched only when an incident is selected. */
export function useIncident(id: string | null, enabled: boolean) {
  return useQuery({
    queryKey: queryKeys.admin.incidentDetail(id ?? "none"),
    queryFn: () => getIncident(id as string),
    enabled: enabled && id !== null,
  });
}

export type IncidentActionKind = "acknowledge" | "resolve" | "close";

/** Runs an incident transition and refreshes the list and selected detail. */
export function useIncidentAction() {
  const queryClient = useQueryClient();
  return useMutation({
    mutationFn: ({ id, kind }: { id: string; kind: IncidentActionKind }): Promise<IncidentDetailDto> => {
      if (kind === "acknowledge") {
        return acknowledgeIncident(id);
      }
      if (kind === "resolve") {
        return resolveIncident(id);
      }
      return closeIncident(id);
    },
    onSuccess: (detail) => {
      queryClient.setQueryData(queryKeys.admin.incidentDetail(detail.incident.id), detail);
      return queryClient.invalidateQueries({ queryKey: queryKeys.admin.incidents() });
    },
  });
}
