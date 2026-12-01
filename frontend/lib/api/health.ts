import { apiBase, logApi } from "./client";
import type { HealthDto } from "./types";
/** Calls the public actuator health endpoint used by the shared consumer contract. */
export async function healthCheck(): Promise<HealthDto> {
  const started = performance.now();
  const response = await fetch(`${apiBase()}/actuator/health`);
  logApi("GET", "/actuator/health", response.status, started);
  if (!response.ok) {
    throw new Error(`Health check failed with status ${response.status}`);
  }
  return (await response.json()) as HealthDto;
}
