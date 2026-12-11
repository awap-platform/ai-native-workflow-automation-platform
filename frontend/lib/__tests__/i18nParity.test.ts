import en from "../../messages/en.json";
import tr from "../../messages/tr.json";
import { locales } from "../i18n";

/** Interpolation placeholders a translation must keep, sorted so order does not matter. */
function placeholders(value: string): string[] {
  return [...value.matchAll(/\{(\w+)\}/g)].map((match) => match[1] ?? "").sort();
}

describe("i18n catalog parity", () => {
  const enKeys = Object.keys(en).sort();
  const trKeys = Object.keys(tr).sort();

  it("has exactly the same keys in every locale", () => {
    expect(trKeys).toEqual(enKeys);
    for (const locale of locales) {
      const catalog = locale === "en" ? en : tr;
      expect(Object.keys(catalog).length).toBeGreaterThan(0);
    }
  });

  it("has no empty translations", () => {
    for (const [key, value] of Object.entries(en)) {
      expect(typeof value).toBe("string");
      if (value.trim().length === 0) {
        throw new Error(`Empty translation: en.${key}`);
      }
    }
    for (const [key, value] of Object.entries(tr)) {
      expect(typeof value).toBe("string");
      if (value.trim().length === 0) {
        throw new Error(`Empty translation: tr.${key}`);
      }
    }
  });

  // Issue #530: a translated screen that drops a placeholder renders a blank or a raw `{slug}`, so
  // the parameter set is part of the parity contract for the signup verification panel.
  it("keeps the same interpolation placeholders in the signup verification panel", () => {
    const english = en as Record<string, string>;
    const keys = [
      "register.pending.title",
      "register.pending.body",
      "register.pending.hint",
      "register.pending.resend",
      "register.pending.resent",
      "register.pending.error",
    ];
    for (const locale of locales) {
      const catalog = (locale === "en" ? en : tr) as Record<string, string>;
      for (const key of keys) {
        const translated = catalog[key];
        if (!translated) {
          throw new Error(`${locale}.${key} is missing from the catalog`);
        }
        expect(placeholders(translated)).toEqual(placeholders(english[key] ?? ""));
      }
    }
    expect(placeholders(english["register.pending.body"] ?? "")).toEqual(["email", "slug"]);
  });
});
