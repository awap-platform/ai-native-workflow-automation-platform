import type { Config } from "jest";
import nextJest from "next/jest.js";

const createJestConfig = nextJest({ dir: "./" });

const config: Config = {
  testEnvironment: "jsdom",
  setupFilesAfterEnv: ["<rootDir>/jest.setup.ts"],
  moduleNameMapper: {
    "^@/(.*)$": "<rootDir>/$1",
  },
  testPathIgnorePatterns: [
    "<rootDir>/node_modules/",
    "<rootDir>/.next/",
    "<rootDir>/e2e/",
    // Guard scripts use the Node built-in test runner (`pnpm test:scripts`).
    "<rootDir>/scripts/test/",
  ],
  coverageProvider: "v8",
  // json-summary feeds coverage-trend.mjs; json feeds the changed-line gate.
  coverageReporters: ["text-summary", "json-summary", "json", "lcov"],
  collectCoverageFrom: [
    "lib/**/*.{ts,tsx}",
    "components/**/*.{ts,tsx}",
    "!**/*.d.ts",
    "!**/__tests__/**",
    "!**/node_modules/**",
  ],
  // Ratchet floor measured on the tree at issue #416, raised with the branch ratchet (issue #546):
  // measured statements 75.78-75.79%, branches 82.58-82.61%, functions 70.74%, lines 75.78-75.79%
  // across local and CI runs. The committed JSON baseline (75.70/82.50/70.70/75.70) is the strict
  // ratchet (branch tolerance 0); these floors are the secondary Jest guard. Raise them after
  // each coverage improvement; never lower them.
  coverageThreshold: {
    global: {
      statements: 75,
      branches: 82,
      functions: 70,
      lines: 75,
    },
  },
};

export default createJestConfig(config);
