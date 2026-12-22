import { authFetch, authPost, authPut } from "./client";
import type {
  IncidentDetailDto,
  IncidentNotePayload,
  IncidentRequestPayload,
  IncidentSummaryDto,
} from "./types";

export function listIncidents(): Promise<IncidentSummaryDto[]> {
  return authFetch<IncidentSummaryDto[]>("/api/v1/incidents");
}

export function getIncident(id: string): Promise<IncidentDetailDto> {
  return authFetch<IncidentDetailDto>(`/api/v1/incidents/${encodeURIComponent(id)}`);
}

export function createIncident(payload: IncidentRequestPayload): Promise<IncidentDetailDto> {
  return authPost<IncidentDetailDto>("/api/v1/incidents", payload);
}

export function updateIncident(
  id: string,
  payload: IncidentRequestPayload,
): Promise<IncidentDetailDto> {
  return authPut<IncidentDetailDto>(
    `/api/v1/incidents/${encodeURIComponent(id)}`,
    payload,
  );
}

export function acknowledgeIncident(id: string): Promise<IncidentDetailDto> {
  return authPost<IncidentDetailDto>(`/api/v1/incidents/${encodeURIComponent(id)}/acknowledge`, {});
}

export function resolveIncident(id: string): Promise<IncidentDetailDto> {
  return authPost<IncidentDetailDto>(`/api/v1/incidents/${encodeURIComponent(id)}/resolve`, {});
}

export function closeIncident(id: string): Promise<IncidentDetailDto> {
  return authPost<IncidentDetailDto>(`/api/v1/incidents/${encodeURIComponent(id)}/close`, {});
}

export function appendIncidentNote(
  id: string,
  payload: IncidentNotePayload,
): Promise<IncidentDetailDto> {
  return authPost<IncidentDetailDto>(
    `/api/v1/incidents/${encodeURIComponent(id)}/notes`,
    payload,
  );
}
