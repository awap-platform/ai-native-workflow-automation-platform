#!/usr/bin/env node
// Shared exit-code contract for the repository gates (issues #426 and #525).
//
// 0 = the gate evaluated its input and found nothing
// 1 = the gate evaluated its input and found a problem
// 2 = the gate could not evaluate its input (missing, empty, truncated, unparsable or wrong schema)
//
// A gate that reads garbage must never decide that "nothing was found" means "nothing is wrong".
// The helpers below classify the two failure kinds so every script reports them the same way and
// `scripts/ci/run-gate.mjs` only has to map 2 to a red build.

import { readFileSync } from "node:fs";

/** Exit codes as the CI contract defines them. */
export const EXIT = { PASS: 0, FAIL: 1, UNDECIDABLE: 2 };

/** Raised when an input cannot be evaluated: missing, empty, unparsable or the wrong shape. */
export class GateInputError extends Error {
  constructor(reason) {
    super(reason);
    this.name = "GateInputError";
  }
}

/**
 * Reads a required text input.
 *
 * <p>A missing, unreadable or empty file is undecidable input, not a clean result: the gate has
 * nothing to evaluate and must fail closed.
 */
export function readInput(file, label) {
  if (!file) {
    throw new GateInputError(`${label}: no input path was given`);
  }
  let text;
  try {
    text = readFileSync(file, "utf8");
  } catch (error) {
    throw new GateInputError(`${label}: cannot read ${file} (${error.code ?? error.message})`);
  }
  if (text.trim() === "") {
    throw new GateInputError(`${label}: ${file} is empty`);
  }
  return text;
}

/** Reads a required JSON input; missing, empty or malformed JSON is undecidable input. */
export function readJson(file, label) {
  const text = readInput(file, label);
  try {
    return JSON.parse(text);
  } catch (error) {
    throw new GateInputError(`${label}: ${file} is not valid JSON (${error.message})`);
  }
}

/**
 * Requires a JSON document to be an object, which every gate input in this repository is.
 * A different top-level type is a schema error, so the gate cannot evaluate a field.
 */
export function requireObject(document, label) {
  if (!document || typeof document !== "object" || Array.isArray(document)) {
    throw new GateInputError(`${label}: the document must be a JSON object`);
  }
  return document;
}

/** Prints the one-line reason for an undecidable gate and returns its exit code. */
export function reportUndecidable(label, error) {
  const reason = error instanceof GateInputError ? error.message : `${label}: ${error.message}`;
  console.error(`${reason} [exit 2: cannot evaluate input]`);
  return EXIT.UNDECIDABLE;
}
