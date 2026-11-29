/**
 * Kubernetes liveness probe (issue #406). It proves the Next.js process can answer; it never
 * checks downstream dependencies, so a backend or database outage cannot restart every replica.
 */
export function livenessPayload(): Record<string, string> {
  return { status: "UP", component: "frontend" };
}

export function GET(): Response {
  return Response.json(livenessPayload());
}
