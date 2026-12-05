import {
  assessPassword,
  firstPasswordProblem,
  passwordIsAcceptable,
  DEFAULT_PASSWORD_RULES,
  PASSWORD_MIN_LENGTH,
} from "../passwordPolicy";

describe("password policy", () => {
  it("accepts a strong, matching password", () => {
    const password = "Str0ng-Passw0rd!";
    const assessment = assessPassword(password);
    expect(assessment.valid).toBe(true);
    expect(assessment.strength).toBe("strong");
    expect(assessment.checks.length).toBe(true);
    expect(passwordIsAcceptable(password, password)).toBe(true);
  });

  it("rejects short, two-class and mismatched passwords", () => {
    expect(assessPassword("short").valid).toBe(false);
    expect(assessPassword("alllowercase1").valid).toBe(false);
    expect(passwordIsAcceptable("Str0ng-Passw0rd!", "Other-Passw0rd!")).toBe(false);
    expect(PASSWORD_MIN_LENGTH).toBe(12);
  });

  it("accepts a passphrase without character classes", () => {
    expect(assessPassword("correct horse battery staple").valid).toBe(true);
  });

  it("uses the rules served by the backend", () => {
    const strict = { ...DEFAULT_PASSWORD_RULES, minLength: 20, minClasses: 4 };
    const relaxed = { ...DEFAULT_PASSWORD_RULES, minLength: 8, minClasses: 2 };

    expect(assessPassword("Str0ng-Passw0rd!", strict).valid).toBe(false);
    expect(assessPassword("Str0ng-Passw0rd!", relaxed).valid).toBe(true);
  });

  it("rejects a password above the maximum length", () => {
    expect(assessPassword("Aa1!" + "a".repeat(130)).valid).toBe(false);
  });

  it("reports the first unmet requirement", () => {
    expect(firstPasswordProblem("abc")).toBe("length");
    expect(firstPasswordProblem("abcdefghijkl")).toBe("upper");
    expect(firstPasswordProblem("Abcdefghijkl")).toBe("digit");
    // 12 characters with three classes satisfy the default rule set.
    expect(firstPasswordProblem("Abcdefghijk1")).toBeNull();
    expect(
      firstPasswordProblem("Abcdefghijk1", { ...DEFAULT_PASSWORD_RULES, minClasses: 4 }),
    ).toBe("symbol");
    expect(firstPasswordProblem("Abcdefghij1!")).toBeNull();
  });
});
