import { livenessPayload } from "../live/route";
import { readinessPayload } from "../ready/route";

describe("frontend health endpoints (issue #406)", () => {
  it("reports liveness without probing dependencies", () => {
    expect(livenessPayload()).toEqual({ status: "UP", component: "frontend" });
  });

  it("reports readiness with the frontend component", () => {
    expect(readinessPayload()).toEqual({ status: "UP", component: "frontend", ready: true });
  });
});
