import { apiBase, logApi } from "./client";

/**
 * Server-side password policy published by `GET /api/v1/auth/password-policy` (issue #422).
 *
 * The browser renders its hints and its client-side check from this document instead of hard-coding
 * a second copy: the policy used to live only here, which is how the UI (12 characters) and the API
 * (8) drifted apart. The server decision remains authoritative — this is UX only.
 */
export interface PasswordPolicyRule {
  code: string;
  message: string;
}

export interface PasswordPolicyDto {
  minLength: number;
  maxLength: number;
  minClasses: number;
  passphraseMinLength: number;
  historyDepth: number;
  weakPasswordCount: number;
  rules: PasswordPolicyRule[];
}

/** Fallback used when the policy endpoint is unreachable; mirrors the backend defaults. */
export const DEFAULT_PASSWORD_POLICY: PasswordPolicyDto = {
  minLength: 12,
  maxLength: 128,
  minClasses: 3,
  passphraseMinLength: 20,
  historyDepth: 5,
  weakPasswordCount: 0,
  rules: [],
};

let cached: PasswordPolicyDto | null = null;

export async function fetchPasswordPolicy(): Promise<PasswordPolicyDto> {
  if (cached) {
    return cached;
  }
  const started = performance.now();
  try {
    const response = await fetch(`${apiBase()}/api/v1/auth/password-policy`, {
      credentials: "include",
    });
    logApi("GET", "/api/v1/auth/password-policy", response.status, started);
    if (!response.ok) {
      return DEFAULT_PASSWORD_POLICY;
    }
    const body = (await response.json()) as PasswordPolicyDto;
    cached = { ...DEFAULT_PASSWORD_POLICY, ...body };
    return cached;
  } catch {
    // Network failure: the form still renders with the documented defaults.
    return DEFAULT_PASSWORD_POLICY;
  }
}

/** Test seam: forget the cached document. */
export function resetPasswordPolicyCache(): void {
  cached = null;
}
