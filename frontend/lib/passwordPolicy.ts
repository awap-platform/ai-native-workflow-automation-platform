/**
 * Client-side password policy (UI/UX phase 2).
 *
 * The rules are served by the backend (`GET /api/v1/auth/password-policy`, issue #422) and passed
 * in as `PasswordPolicyConfig`; the defaults below mirror the server so the form still renders when
 * the call fails. This module is pure and shared by the register wizard and invitation acceptance.
 *
 * The browser check is UX only: the server decision is authoritative.
 */
export interface PasswordPolicyConfig {
  minLength: number;
  maxLength: number;
  minClasses: number;
  passphraseMinLength: number;
}

/** Backend defaults; kept in sync with `PasswordPolicy` on the server. */
export const DEFAULT_PASSWORD_RULES: PasswordPolicyConfig = {
  minLength: 12,
  maxLength: 128,
  minClasses: 3,
  passphraseMinLength: 20,
};

/** @deprecated use {@link DEFAULT_PASSWORD_RULES}.minLength */
export const PASSWORD_MIN_LENGTH = DEFAULT_PASSWORD_RULES.minLength;

export interface PasswordChecks {
  length: boolean;
  lower: boolean;
  upper: boolean;
  digit: boolean;
  symbol: boolean;
}

export type PasswordStrength = "weak" | "fair" | "good" | "strong";

export interface PasswordAssessment {
  valid: boolean;
  score: number;
  strength: PasswordStrength;
  checks: PasswordChecks;
}

const SYMBOL_PATTERN = /[^A-Za-z0-9]/;

export function assessPassword(
  password: string,
  rules: PasswordPolicyConfig = DEFAULT_PASSWORD_RULES,
): PasswordAssessment {
  const checks: PasswordChecks = {
    length: password.length >= rules.minLength && password.length <= rules.maxLength,
    lower: /[a-z]/.test(password),
    upper: /[A-Z]/.test(password),
    digit: /\d/.test(password),
    symbol: SYMBOL_PATTERN.test(password),
  };
  const score = Object.values(checks).filter(Boolean).length;
  const strength: PasswordStrength =
    score <= 2 ? "weak" : score === 3 ? "fair" : score === 4 ? "good" : "strong";
  const classCount = [checks.lower, checks.upper, checks.digit, checks.symbol].filter(
    (present) => present,
  ).length;
  const classesSatisfied = classCount >= rules.minClasses;
  const passphrase = password.length >= rules.passphraseMinLength;
  return {
    valid: checks.length && (classesSatisfied || passphrase),
    score,
    strength,
    checks,
  };
}

/** Returns the first unmet password requirement key, if any. */
export function firstPasswordProblem(
  password: string,
  rules: PasswordPolicyConfig = DEFAULT_PASSWORD_RULES,
): keyof PasswordChecks | null {
  const { valid, checks } = assessPassword(password, rules);
  if (valid) {
    return null;
  }
  const order: Array<keyof PasswordChecks> = ["length", "upper", "lower", "digit", "symbol"];
  return order.find((key) => !checks[key]) ?? "length";
}

/** True when the password confirmation matches and the policy is satisfied. */
export function passwordIsAcceptable(
  password: string,
  confirmation: string,
  rules: PasswordPolicyConfig = DEFAULT_PASSWORD_RULES,
): boolean {
  return assessPassword(password, rules).valid && password === confirmation;
}
