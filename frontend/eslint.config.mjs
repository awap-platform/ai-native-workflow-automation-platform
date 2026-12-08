import { defineConfig, globalIgnores } from "eslint/config";
import nextVitals from "eslint-config-next/core-web-vitals";
import nextTs from "eslint-config-next/typescript";
import prettier from "eslint-config-prettier";

const eslintConfig = defineConfig([
  ...nextVitals,
  ...nextTs,
  prettier,
  // Override default ignores of eslint-config-next.
  globalIgnores([
    // Default ignores of eslint-config-next:
    ".next/**",
    "out/**",
    "build/**",
    "next-env.d.ts",
  ]),
  // Issue 429: an API call must never be printed in a production build. `app/` and
  // `components/` keep warn/error (and `info` for server-route ingest lines); `lib/` is
  // closed, except the monitoring module that owns the structured event.
  {
    files: ["app/**/*.{ts,tsx}", "components/**/*.{ts,tsx}"],
    rules: { "no-console": ["error", { allow: ["warn", "error", "info"] }] },
  },
  {
    files: ["lib/**/*.{ts,tsx}"],
    rules: { "no-console": "error" },
  },
  {
    files: ["lib/monitoring.ts"],
    rules: { "no-console": "off" },
  },
]);

export default eslintConfig;
