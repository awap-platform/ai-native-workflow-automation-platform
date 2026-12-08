import assert from "node:assert/strict";
import { test } from "node:test";

import {
  basePromptName,
  detectModifiedVersions,
  isVersionedPromptName,
  localeOf,
  parseRegistry,
  placeholdersOf,
  validateLocaleParity,
  validatePromptFiles,
  validateRegistry,
} from "../check-prompt-versions.mjs";

test("accepts versioned prompt names", () => {
  for (const name of [
    "chat-v1.md",
    "workflow-discovery-v2.1.md",
    "extract-v1.2.3.md",
    "chat-v1.tr.md",
    "workflow-discovery-v2.1.en.md",
  ]) {
    assert.equal(isVersionedPromptName(name), true, name);
  }
});

test("rejects unversioned or malformed names", () => {
  for (const name of ["chat.md", "chat-v.md", "Chat-v1.md", "chat-1.md", "chat-v1.txt"]) {
    assert.equal(isVersionedPromptName(name), false, name);
  }
});

test("reports invalid prompt files and ignores non-Markdown files", () => {
  assert.deepEqual(validatePromptFiles(["chat.md", "notes.txt", "chat-v1.md"]), [
    "Prompt file does not match <key>-v<version>[.<locale>].md: chat.md",
  ]);
});

test("parses the registry and detects duplicate keys", () => {
  const { registry, errors } = parseRegistry('PROMPTS = {"chat": "chat-v1.md", "chat": "chat-v2.md"}');
  assert.equal(registry.get("chat"), "chat-v2.md");
  assert.deepEqual(errors, ["Duplicate prompt key in registry: chat"]);
});

test("enforces registry and file parity", () => {
  const errors = validateRegistry(
    ["chat-v1.md", "orphan-v1.md"],
    new Map([
      ["chat", "chat-v1.md"],
      ["missing", "missing-v1.md"],
    ]),
  );
  assert.deepEqual(errors, [
    "Registry key 'missing' points at a missing prompt file: missing-v1.md",
    "Prompt file is not registered: orphan-v1.md",
  ]);
});

test("splits a translation name into its base and locale", () => {
  assert.equal(basePromptName("chat-v1.tr.md"), "chat-v1.md");
  assert.equal(basePromptName("chat-v1.md"), "chat-v1.md");
  assert.equal(localeOf("chat-v1.tr.md"), "tr");
  assert.equal(localeOf("chat-v1.md"), null);
});

test("rejects a locale outside locales.json", () => {
  assert.deepEqual(validatePromptFiles(["chat-v1.de.md"], ["en", "tr"]), [
    "Prompt file carries an unsupported locale 'de': chat-v1.de.md",
  ]);
});

test("locale parity passes when both locales keep placeholders and sections", () => {
  const files = ["chat-v1.md", "chat-v1.tr.md"];
  const read = (name) =>
    name === "chat-v1.md"
      ? "# Chat\n\nHello {{name}} from {{tenant}}\n"
      : "# Sohbet\n\nMerhaba {{name}}, {{tenant}}\n";
  assert.deepEqual(
    validateLocaleParity(files, new Map([["chat", "chat-v1.md"]]), ["en", "tr"], read),
    [],
  );
});

test("a missing translation fails", () => {
  const errors = validateLocaleParity(
    ["chat-v1.md"],
    new Map([["chat", "chat-v1.md"]]),
    ["en", "tr"],
    () => "# Chat\n",
  );
  assert.deepEqual(errors, ["Prompt 'chat' is missing the 'tr' locale file: chat-v1.tr.md"]);
});

test("a translation with an extra or missing placeholder fails", () => {
  const files = ["chat-v1.md", "chat-v1.tr.md"];
  const errors = validateLocaleParity(files, new Map([["chat", "chat-v1.md"]]), ["en", "tr"], (name) =>
    name === "chat-v1.md" ? "# Chat {{name}}\n" : "# Sohbet {{name}} {{extra}}\n",
  );
  assert.ok(errors.some((error) => /unknown placeholder: \{\{extra\}\}/.test(error)));
  assert.ok(errors.some((error) => /missing the placeholder: \{\{name\}\}/.test(error)) === false);
});

test("a translation with a different section count fails", () => {
  const errors = validateLocaleParity(
    ["chat-v1.md", "chat-v1.tr.md"],
    new Map([["chat", "chat-v1.md"]]),
    ["en", "tr"],
    (name) => (name === "chat-v1.md" ? "# A\n## B\n" : "# A\n"),
  );
  assert.deepEqual(errors, ["Prompt 'chat-v1.tr.md' has 0 sections; 'chat-v1.md' has 1"]);
});

test("placeholdersOf reads the set of template variables", () => {
  assert.deepEqual([...placeholdersOf("{{a}} and {{ b }}")], ["a", "b"]);
});

test("detects modifications and deletions of immutable versions", () => {
  // The caller passes only git diff paths from --diff-filter=MD, so a newly added version file is
  // never in this list.
  assert.deepEqual(
    detectModifiedVersions([
      "ai-layer/app/prompts/chat-v1.md",
      "ai-layer/app/other.txt",
    ]),
    ["ai-layer/app/prompts/chat-v1.md"],
  );
});
