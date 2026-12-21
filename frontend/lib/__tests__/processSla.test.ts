import {
  formatSlaDuration,
  formatWarningOffsets,
  parseProcessSla,
  rawProcessSla,
} from "../processSla";

describe("parseProcessSla", () => {
  it("reads second and minute forms into canonical seconds", () => {
    expect(
      parseProcessSla(
        JSON.stringify({ processSla: { targetSeconds: 3600, warningOffsetsSeconds: [600, 1800] } }),
      ),
    ).toEqual({ targetSeconds: 3600, warningOffsetsSeconds: [600, 1800] });
    expect(
      parseProcessSla(
        JSON.stringify({ processSla: { targetMinutes: 90, warningOffsetsMinutes: [15, 30] } }),
      ),
    ).toEqual({ targetSeconds: 5400, warningOffsetsSeconds: [900, 1800] });
    expect(parseProcessSla(JSON.stringify({ processSla: { targetSeconds: 120 } }))).toEqual({
      targetSeconds: 120,
      warningOffsetsSeconds: [],
    });
  });

  it("returns null for absent or malformed policies", () => {
    expect(parseProcessSla(JSON.stringify({ nodes: [] }))).toBeNull();
    expect(parseProcessSla("not json")).toBeNull();
    expect(parseProcessSla(JSON.stringify({ processSla: "1h" }))).toBeNull();
    expect(parseProcessSla(JSON.stringify({ processSla: { targetSeconds: 0 } }))).toBeNull();
    expect(parseProcessSla(JSON.stringify({ processSla: { targetSeconds: 10.5 } }))).toBeNull();
    expect(
      parseProcessSla(
        JSON.stringify({ processSla: { targetSeconds: 60, warningOffsetsSeconds: "soon" } }),
      ),
    ).toBeNull();
    expect(
      parseProcessSla(
        JSON.stringify({ processSla: { targetSeconds: 60, warningOffsetsSeconds: [0] } }),
      ),
    ).toBeNull();
    expect(parseProcessSla(JSON.stringify({ processSla: { targetSeconds: 60, targetMinutes: 1 } })))
      .toEqual({ targetSeconds: 60, warningOffsetsSeconds: [] });
  });
});

describe("rawProcessSla", () => {
  it("returns the raw node for a lossless save and undefined otherwise", () => {
    const raw = { targetMinutes: 30 };
    expect(rawProcessSla(JSON.stringify({ processSla: raw }))).toEqual(raw);
    expect(rawProcessSla(JSON.stringify({ nodes: [] }))).toBeUndefined();
    expect(rawProcessSla("broken")).toBeUndefined();
  });
});

describe("formatSlaDuration and formatWarningOffsets", () => {
  it("renders compact durations", () => {
    expect(formatSlaDuration(45)).toBe("45s");
    expect(formatSlaDuration(60)).toBe("1m");
    expect(formatSlaDuration(900)).toBe("15m");
    expect(formatSlaDuration(3600)).toBe("1h");
    expect(formatSlaDuration(5400)).toBe("1h 30m");
    expect(formatSlaDuration(3661)).toBe("1h 1m 1s");
    expect(formatSlaDuration(0)).toBe("0s");
  });

  it("renders the warning summary or a neutral line", () => {
    expect(formatWarningOffsets([])).toBe("No warnings configured.");
    expect(formatWarningOffsets([900, 1800])).toBe(
      "Warnings: 15m, 30m before the deadline.",
    );
  });
});
