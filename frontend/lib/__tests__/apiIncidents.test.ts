import {
  acknowledgeIncident,
  appendIncidentNote,
  closeIncident,
  createIncident,
  getIncident,
  listIncidents,
  resolveIncident,
  updateIncident,
  type IncidentRequestPayload,
} from "../api";

const fetchMock = jest.fn();

function response(status: number, body: unknown = {}): Response {
  return {
    ok: status >= 200 && status < 300,
    status,
    json: async () => body,
    headers: new Headers(),
  } as unknown as Response;
}

const PAYLOAD: IncidentRequestPayload = {
  title: "Tenant outage",
  summary: null,
  impact: ["TENANT_WIDE_OUTAGE"],
  overrideSeverity: null,
  overrideJustification: null,
};

describe("incident API helpers", () => {
  beforeEach(() => {
    fetchMock.mockReset();
    global.fetch = fetchMock as unknown as typeof fetch;
    document.cookie = "XSRF-TOKEN=csrf-token; path=/";
  });

  it("lists and reads incidents", async () => {
    fetchMock
      .mockResolvedValueOnce(response(200, [{ id: "inc-1" }]))
      .mockResolvedValueOnce(response(200, { incident: { id: "inc-1" }, timeline: [] }));

    await expect(listIncidents()).resolves.toEqual([{ id: "inc-1" }]);
    await expect(getIncident("inc 1")).resolves.toEqual({
      incident: { id: "inc-1" },
      timeline: [],
    });
    expect(fetchMock.mock.calls[0]?.[0]).toMatch(/\/api\/v1\/incidents$/);
    expect(fetchMock.mock.calls[1]?.[0]).toMatch(/\/api\/v1\/incidents\/inc%201$/);
  });

  it("creates, updates and appends notes with CSRF headers", async () => {
    fetchMock
      .mockResolvedValueOnce(response(201, { incident: { id: "inc-1" }, timeline: [] }))
      .mockResolvedValueOnce(response(200, { incident: { id: "inc-1" }, timeline: [] }))
      .mockResolvedValueOnce(response(200, { incident: { id: "inc-1" }, timeline: [] }));

    await createIncident(PAYLOAD);
    await updateIncident("inc-1", PAYLOAD);
    await appendIncidentNote("inc-1", { note: "Investigating" });

    expect(fetchMock.mock.calls[0]?.[1]).toMatchObject({ method: "POST" });
    expect(fetchMock.mock.calls[1]?.[1]).toMatchObject({ method: "PUT" });
    expect(fetchMock.mock.calls[2]?.[0]).toMatch(/\/api\/v1\/incidents\/inc-1\/notes$/);
    const postInit = fetchMock.mock.calls[0]?.[1] as RequestInit;
    expect((postInit.headers as Record<string, string>)["X-XSRF-TOKEN"]).toBe("csrf-token");
    expect(JSON.parse(String(postInit.body))).toEqual(PAYLOAD);
    const noteInit = fetchMock.mock.calls[2]?.[1] as RequestInit;
    expect(JSON.parse(String(noteInit.body))).toEqual({ note: "Investigating" });
  });

  it("posts the acknowledge, resolve and close transitions", async () => {
    fetchMock
      .mockResolvedValue(response(200, { incident: { id: "inc-1" }, timeline: [] }));

    await acknowledgeIncident("inc-1");
    await resolveIncident("inc-1");
    await closeIncident("inc-1");

    expect(fetchMock.mock.calls.map((call) => call[0])).toEqual([
      expect.stringMatching(/\/api\/v1\/incidents\/inc-1\/acknowledge$/),
      expect.stringMatching(/\/api\/v1\/incidents\/inc-1\/resolve$/),
      expect.stringMatching(/\/api\/v1\/incidents\/inc-1\/close$/),
    ]);
    expect(fetchMock.mock.calls.every((call) => (call[1] as RequestInit).method === "POST")).toBe(
      true,
    );
  });
});
