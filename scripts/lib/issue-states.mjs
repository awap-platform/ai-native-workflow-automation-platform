// Tracking issue state lookup (issues #728 and #729).
//
// Documentation gates that require a Partial, Planned or not-yet-implemented row to point at an
// open tracking issue read the issue state from an offline JSON snapshot or the GitHub REST API.
// The label prefixes the error text so each gate reports with its own name.

import { readFileSync } from "node:fs";

import { GateInputError } from "./gate-exit.mjs";

const DEFAULT_LABEL = "issue-states";

/** Loads an offline issue-state snapshot: a JSON object such as {"663": "closed"}. */
export function loadIssueStates(path, label = DEFAULT_LABEL) {
  let text;
  try {
    text = readFileSync(path, "utf8");
  } catch (readError) {
    throw new GateInputError(
      `${label}: cannot read issue states ${path} (${readError.code ?? readError.message})`,
    );
  }
  let document;
  try {
    document = JSON.parse(text);
  } catch (parseError) {
    throw new GateInputError(`${label}: ${path} is not valid JSON (${parseError.message})`);
  }
  if (!document || typeof document !== "object" || Array.isArray(document)) {
    throw new GateInputError(`${label}: ${path} must map issue numbers to open or closed`);
  }
  const states = new Map();
  for (const [key, value] of Object.entries(document)) {
    if (!/^\d+$/.test(key)) {
      throw new GateInputError(`${label}: ${path} has a non-numeric issue key "${key}"`);
    }
    if (value !== "open" && value !== "closed") {
      throw new GateInputError(
        `${label}: ${path} state for #${key} must be open or closed (found ${JSON.stringify(value)})`,
      );
    }
    states.set(Number(key), value);
  }
  return states;
}

/** Reads the live state of each issue from the GitHub REST API. */
export async function fetchIssueStates(
  numbers,
  { repo, token, label = DEFAULT_LABEL, fetchImpl = fetch, apiUrl = "https://api.github.com" } = {},
) {
  if (!repo || !token) {
    throw new GateInputError(`${label}: live issue state needs a repository and a token`);
  }
  const base = String(apiUrl || "https://api.github.com").replace(/\/+$/, "");
  const states = new Map();
  for (const number of numbers) {
    const response = await fetchImpl(`${base}/repos/${repo}/issues/${number}`, {
      headers: {
        Accept: "application/vnd.github+json",
        Authorization: `Bearer ${token}`,
        "X-GitHub-Api-Version": "2022-11-28",
      },
    });
    if (!response.ok) {
      throw new GateInputError(`${label}: GitHub API answered ${response.status} for #${number}`);
    }
    const issue = await response.json();
    states.set(number, issue?.state === "closed" ? "closed" : "open");
  }
  return states;
}
