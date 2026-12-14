#!/usr/bin/env node
// Prompt version governance (issue #289 / ADR-0008).
//
// Validates the immutable version-file naming schema, the registry/file parity and rejects a diff
// that edits, renames or deletes an existing prompt version.

import { execFileSync } from "node:child_process";
import { existsSync, readdirSync, readFileSync } from "node:fs";
import { join } from "node:path";
import process from "node:process";
import { pathToFileURL } from "node:url";

// `<key>-v<version>[.<locale>].md`; the base file is English, a translation carries the locale
// suffix (issue 433).
const NAME_PATTERN = /^[a-z0-9][a-z0-9-]*-v\d+(?:\.\d+){0,2}(?:\.[a-z]{2})?\.md$/;
const PLACEHOLDER_PATTERN = /\{\{\s*([a-zA-Z0-9_]+)\s*\}\}/g;

/** Base version file: strips a `.<locale>` suffix from a translation. */
export function basePromptName(name) {
  return name.replace(/\.[a-z]{2}\.md$/, ".md");
}

/** Locale encoded in a prompt file name, or null for the English base file. */
export function localeOf(name) {
  const match = /\.([a-z]{2})\.md$/.exec(name);
  return match ? match[1] : null;
}

export function placeholdersOf(content) {
  return new Set([...content.matchAll(PLACEHOLDER_PATTERN)].map((match) => match[1]));
}

export function sectionCount(content) {
  return content.split("\n").filter((line) => line.startsWith("## ")).length;
}

export function isVersionedPromptName(name) {
  return NAME_PATTERN.test(name);
}

export function validatePromptFiles(files, locales = ["en", "tr"]) {
  const errors = [];
  for (const name of files) {
    if (!name.endsWith(".md")) {
      continue;
    }
    if (!isVersionedPromptName(name)) {
      errors.push(`Prompt file does not match <key>-v<version>[.<locale>].md: ${name}`);
      continue;
    }
    const locale = localeOf(name);
    if (locale !== null && !locales.includes(locale)) {
      errors.push(`Prompt file carries an unsupported locale '${locale}': ${name}`);
    }
  }
  return errors;
}

export function parseRegistry(source) {
  const errors = [];
  const registry = new Map();
  const pattern = /"([a-z0-9_]+)"\s*:\s*"([^"]+\.md)"/g;
  let match;
  while ((match = pattern.exec(source)) !== null) {
    const [, key, file] = match;
    if (registry.has(key)) {
      errors.push(`Duplicate prompt key in registry: ${key}`);
    }
    registry.set(key, file);
  }
  return { registry, errors };
}

export function validateRegistry(files, registry) {
  const errors = [];
  const used = new Map();
  for (const [key, file] of registry.entries()) {
    if (!files.includes(file)) {
      errors.push(`Registry key '${key}' points at a missing prompt file: ${file}`);
    }
    if (!isVersionedPromptName(file)) {
      errors.push(`Registry key '${key}' points at an invalid version file: ${file}`);
    }
    if (used.has(file)) {
      errors.push(`Prompt file '${file}' is registered by both '${used.get(file)}' and '${key}'`);
    }
    used.set(file, key);
  }
  for (const file of files) {
    if (!file.endsWith(".md")) {
      continue;
    }
    if (![...registry.values()].includes(basePromptName(file))) {
      errors.push(`Prompt file is not registered: ${file}`);
    }
  }
  return errors;
}

/**
 * Locale parity (issue 433): every registered key has a file for every locale, translations keep
 * the English placeholder set and section structure, and an unknown placeholder fails.
 */
export function validateLocaleParity(files, registry, locales, readFile) {
  const errors = [];
  const byName = new Map(files.map((name) => [name, name]));
  for (const [key, base] of registry.entries()) {
    if (!byName.has(base)) {
      continue;
    }
    const reference = readFile(base);
    const referencePlaceholders = placeholdersOf(reference);
    const referenceSections = sectionCount(reference);
    for (const locale of locales) {
      const expected = locale === "en" ? base : `${base.slice(0, -3)}.${locale}.md`;
      if (!byName.has(expected)) {
        errors.push(`Prompt '${key}' is missing the '${locale}' locale file: ${expected}`);
        continue;
      }
      if (locale === "en") {
        continue;
      }
      const content = readFile(expected);
      const placeholders = placeholdersOf(content);
      for (const placeholder of placeholders) {
        if (!referencePlaceholders.has(placeholder)) {
          errors.push(
            `Prompt '${expected}' introduces an unknown placeholder: {{${placeholder}}}`,
          );
        }
      }
      for (const placeholder of referencePlaceholders) {
        if (!placeholders.has(placeholder)) {
          errors.push(
            `Prompt '${expected}' is missing the placeholder: {{${placeholder}}}`,
          );
        }
      }
      if (sectionCount(content) !== referenceSections) {
        errors.push(
          `Prompt '${expected}' has ${sectionCount(content)} sections; '${base}' has ${referenceSections}`,
        );
      }
    }
  }
  return errors;
}

const REVIEW_FIELDS = [
  "Prompt file:",
  "Locale:",
  "Prompt version:",
  "Reviewer:",
  "Reviewed at:",
  "Sign-off:",
];
const REVIEW_CHECKLIST_SIZE = 6;

/**
 * Human review records (issue 544): every registered prompt version needs a complete, signed
 * review checklist for every non-English locale. A missing record or an unchecked item fails.
 */
export function validatePromptReviews(registry, locales, readReview) {
  const errors = [];
  for (const [key, base] of registry.entries()) {
    const stem = base.slice(0, -3);
    for (const locale of locales) {
      if (locale === "en") {
        continue;
      }
      const path = `${locale}/${stem}.md`;
      const content = readReview(path);
      if (content === null) {
        errors.push(`Prompt '${key}' is missing a '${locale}' review record: ${path}`);
        continue;
      }
      for (const field of REVIEW_FIELDS) {
        if (!content.includes(field)) {
          errors.push(`Review record '${path}' is missing the '${field}' field`);
        }
      }
      if (/^\s*-\s*\[\s\]/m.test(content)) {
        errors.push(`Review record '${path}' still has unchecked checklist items`);
      }
      const checked = (content.match(/^\s*-\s*\[[xX]\]/gm) || []).length;
      if (checked < REVIEW_CHECKLIST_SIZE) {
        errors.push(
          `Review record '${path}' has ${checked} checked items; expected at least ${REVIEW_CHECKLIST_SIZE}`,
        );
      }
    }
  }
  return errors;
}

export function detectModifiedVersions(paths) {
  return paths.filter(
    (path) =>
      path.startsWith("ai-layer/app/prompts/") &&
      path.endsWith(".md") &&
      isVersionedPromptName(path.split("/").at(-1)),
  );
}

export function changedPromptPaths(base) {
  try {
    const output = execFileSync(
      "git",
      ["diff", "--name-only", "--diff-filter=MD", `${base}...HEAD`, "--", "ai-layer/app/prompts"],
      { encoding: "utf8" },
    );
    return output.split("\n").filter(Boolean);
  } catch (error) {
    throw new Error(`Cannot diff prompt files against ${base}: ${error.message}`);
  }
}

export function check({ promptsDir = "ai-layer/app/prompts", registryPath = "ai-layer/app/copilot/prompts.py", reviewsDir = "ai-layer/prompt-reviews", base = null } = {}) {
  const files = readdirSync(promptsDir);
  const source = readFileSync(registryPath, "utf8");
  const { registry, errors: registryErrors } = parseRegistry(source);
  const localesPath = join(promptsDir, "locales.json");
  const locales = existsSync(localesPath)
    ? JSON.parse(readFileSync(localesPath, "utf8"))
    : [];
  const errors = [
    ...(locales.length === 0 ? ["prompts/locales.json is missing or empty"] : []),
    ...validatePromptFiles(files, locales),
    ...registryErrors,
    ...validateRegistry(files, registry),
    ...(locales.length > 0
      ? validateLocaleParity(files, registry, locales, (name) =>
          readFileSync(join(promptsDir, name), "utf8"),
        )
      : []),
    ...(locales.length > 0
      ? validatePromptReviews(registry, locales, (relative) => {
          const path = join(reviewsDir, relative);
          return existsSync(path) ? readFileSync(path, "utf8") : null;
        })
      : []),
  ];
  if (base) {
    const modified = detectModifiedVersions(changedPromptPaths(base));
    for (const path of modified) {
      errors.push(`An existing prompt version is immutable; create a new version instead: ${path}`);
    }
  }
  return { files, registry, errors };
}

export function main(argv = process.argv.slice(2)) {
  const baseIndex = argv.indexOf("--base");
  const base = baseIndex >= 0 ? argv[baseIndex + 1] : null;
  const result = check({ base });
  if (result.errors.length > 0) {
    result.errors.forEach((error) => console.error(`FAIL: ${error}`));
    return 1;
  }
  console.log(
    `Prompt version governance passed: ${result.registry.size} registered immutable prompt(s), review records present.`,
  );
  return 0;
}

if (process.argv[1] && import.meta.url === pathToFileURL(process.argv[1]).href) {
  process.exitCode = main();
}
