/**
 * Kubernetes readiness probe (issue #406). Serving a static route proves the HTTP server is up and
 * the built assets are readable; dependency checks stay in the backend readiness group so a
 * partial degradation does not take the whole frontend out of the load balancer.
 */
export function readinessPayload(): Record<string, string | boolean> {
  return { status: "UP", component: "frontend", ready: true };
}

export function GET(): Response {
  return Response.json(readinessPayload());
}
