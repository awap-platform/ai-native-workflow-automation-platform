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
  // Ratchet floor measured on the tree at issue #416: statements 65.56%, branches 60.91%,
  // functions 60.24%, lines 66.02%. Raise these after each coverage improvement; never lower them.
  coverageThreshold: {
    global: {
      statements: 65,
      branches: 60,
      functions: 60,
      lines: 65,
    },
  },
};

export default createJestConfig(config);
