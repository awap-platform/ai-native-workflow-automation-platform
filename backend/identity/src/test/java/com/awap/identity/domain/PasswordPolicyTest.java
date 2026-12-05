package com.awap.identity.domain;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.io.ByteArrayInputStream;
import java.nio.charset.StandardCharsets;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

/** Server-side password policy rules (issue #422). */
class PasswordPolicyTest {

  private static final PasswordPolicy POLICY =
      new PasswordPolicy(WeakPasswordList.of(List.of("password", "123456", "qwerty")));

  private static PasswordCandidate candidate(String password) {
    return PasswordCandidate.of(password);
  }

  @Test
  void acceptsAStrongPassword() {
    assertThat(POLICY.evaluate(candidate("Str0ng-Passw0rd!"))).isEmpty();
    assertThat(POLICY.isAcceptable(candidate("Str0ng-Passw0rd!"))).isTrue();
  }

  @Test
  void acceptsALongPassphraseWithoutCharacterClasses() {
    String passphrase = "correct horse battery staple";

    assertThat(POLICY.evaluate(candidate(passphrase))).isEmpty();
  }

  @ParameterizedTest
  @ValueSource(strings = {"Short1!", "Abcdefghij1"})
  void rejectsPasswordsThatAreTooShortOrTooSimple(String password) {
    List<PasswordRule> violations = POLICY.evaluate(candidate(password));

    assertThat(violations).isNotEmpty();
    assertThat(violations).doesNotContain(PasswordRule.COMMON_PASSWORD);
  }

  @Test
  void rejectsElevenCharactersAndAcceptsTwelve() {
    assertThat(POLICY.evaluate(candidate("Abcdefghi1!x"))).isEmpty();
    assertThat(POLICY.evaluate(candidate("Abcdefghi1!"))).containsExactly(PasswordRule.TOO_SHORT);
  }

  @Test
  void rejectsAPasswordLongerThanTheHashingBudget() {
    String tooLong = "A1!" + "a".repeat(PasswordPolicy.MAX_LENGTH);

    assertThat(POLICY.evaluate(candidate(tooLong))).containsExactly(PasswordRule.TOO_LONG);
  }

  @Test
  void rejectsFewerThanThreeCharacterClasses() {
    assertThat(POLICY.evaluate(candidate("alllowercaseonly1")))
        .containsExactly(PasswordRule.TOO_FEW_CLASSES);
    assertThat(POLICY.evaluate(candidate("NoLettersNumber1"))).isEmpty();
  }

  @Test
  void rejectsABundledWeakPasswordIgnoringCase() {
    assertThat(POLICY.evaluate(candidate("Password"))).contains(PasswordRule.COMMON_PASSWORD);
    assertThat(POLICY.evaluate(candidate("123456"))).contains(PasswordRule.COMMON_PASSWORD);
  }

  @Test
  void rejectsTheTenantSlugInsideThePassword() {
    PasswordCandidate withSlug =
        candidate("Acme-Corp-2026!").withContext("acme", "someone@example.com", "Someone");

    assertThat(POLICY.evaluate(withSlug)).containsExactly(PasswordRule.CONTAINS_IDENTIFIER);
  }

  @Test
  void rejectsTheEmailLocalPartAndTheFullEmail() {
    PasswordCandidate localPart =
        candidate("Jdoe-Secret-2026!").withContext("tenant", "jdoe@example.com", "J Doe");
    PasswordCandidate fullEmail =
        candidate("jdoe@example.com".toUpperCase()).withContext("tenant", "jdoe@example.com", null);

    assertThat(POLICY.evaluate(localPart)).contains(PasswordRule.CONTAINS_IDENTIFIER);
    assertThat(POLICY.evaluate(fullEmail)).contains(PasswordRule.CONTAINS_IDENTIFIER);
  }

  @Test
  void rejectsANameTokenInsideThePassword() {
    PasswordCandidate candidate =
        candidate("Hasan-2026-Secret!").withContext("tenant", "x@example.com", "Hasan Yilmaz");

    assertThat(POLICY.evaluate(candidate)).containsExactly(PasswordRule.CONTAINS_IDENTIFIER);
  }

  @Test
  void ignoresIdentifiersShorterThanThreeCharacters() {
    PasswordCandidate candidate = candidate("ab-Secret-2026!").withContext("ab", "a@b.co", "Al");

    assertThat(POLICY.evaluate(candidate)).isEmpty();
  }

  @Test
  void rejectsAReusedPasswordFromTheHistory() {
    PasswordMatcher matcher = (raw, encoded) -> encoded.equals("hash:" + raw);
    PasswordCandidate candidate =
        candidate("Str0ng-Passw0rd!")
            .withHistory(List.of("hash:other", "hash:Str0ng-Passw0rd!"), matcher);

    assertThat(POLICY.evaluate(candidate)).containsExactly(PasswordRule.REUSED_PASSWORD);
  }

  @Test
  void skipsTheHistoryCheckWhenThereIsNoHistoryOrNoMatcher() {
    assertThat(
            POLICY.evaluate(candidate("Str0ng-Passw0rd!").withHistory(List.of(), (a, b) -> true)))
        .isEmpty();
    assertThat(
            POLICY.evaluate(
                new PasswordCandidate("Str0ng-Passw0rd!", null, null, null, List.of("hash"), null)))
        .isEmpty();
  }

  @Test
  void acceptsAPasswordThatDiffersFromEveryStoredHash() {
    PasswordMatcher matcher = (raw, encoded) -> encoded.equals("hash:" + raw);
    PasswordCandidate candidate =
        candidate("Str0ng-Passw0rd!").withHistory(List.of("hash:older"), matcher);

    assertThat(POLICY.evaluate(candidate)).isEmpty();
  }

  @Test
  void rejectsBlankAndMissingPasswords() {
    assertThat(POLICY.evaluate(null)).containsExactly(PasswordRule.BLANK);
    assertThat(POLICY.evaluate(candidate(null))).containsExactly(PasswordRule.BLANK);
    assertThat(POLICY.evaluate(candidate("   "))).containsExactly(PasswordRule.BLANK);
  }

  @Test
  void reportsEveryViolationInAStableOrder() {
    PasswordCandidate candidate =
        candidate("acme").withContext("acme", "admin@acme.com", "Admin User");

    assertThat(POLICY.evaluate(candidate))
        .containsExactly(
            PasswordRule.TOO_SHORT, PasswordRule.TOO_FEW_CLASSES, PasswordRule.CONTAINS_IDENTIFIER);
  }

  @Test
  void countsCharacterClasses() {
    assertThat(PasswordPolicy.characterClasses(null)).isZero();
    assertThat(PasswordPolicy.characterClasses("")).isZero();
    assertThat(PasswordPolicy.characterClasses("abc")).isEqualTo(1);
    assertThat(PasswordPolicy.characterClasses("aB")).isEqualTo(2);
    assertThat(PasswordPolicy.characterClasses("aB1")).isEqualTo(3);
    assertThat(PasswordPolicy.characterClasses("aB1!")).isEqualTo(4);
  }

  @Test
  void publishesTheRulesAndTheWeakListSize() {
    PasswordPolicy.Rules rules = POLICY.rules();

    assertThat(rules.minLength()).isEqualTo(PasswordPolicy.MIN_LENGTH);
    assertThat(rules.maxLength()).isEqualTo(PasswordPolicy.MAX_LENGTH);
    assertThat(rules.minClasses()).isEqualTo(PasswordPolicy.MIN_CLASSES);
    assertThat(rules.passphraseMinLength()).isEqualTo(PasswordPolicy.PASSPHRASE_MIN_LENGTH);
    assertThat(rules.historyDepth()).isEqualTo(PasswordPolicy.HISTORY_DEPTH);
    assertThat(rules.weakPasswordCount()).isEqualTo(3);
    assertThat(rules.rules()).containsExactly(PasswordRule.values());
  }

  @Test
  void everyRuleHasAStableCodeAndAMessage() {
    for (PasswordRule rule : PasswordRule.values()) {
      assertThat(rule.code()).startsWith("password.");
      assertThat(rule.message()).isNotBlank();
    }
  }

  @Test
  void theDefaultPolicyLoadsTheBundledList() {
    PasswordPolicy policy = PasswordPolicy.defaultPolicy();

    assertThat(policy).isSameAs(PasswordPolicy.defaultPolicy());
    assertThat(policy.rules().weakPasswordCount()).isGreaterThan(9_000);
  }

  @Test
  void theBundledFactoryAlsoLoadsTheList() {
    assertThat(PasswordPolicy.withBundledWeakPasswordList().rules().weakPasswordCount())
        .isGreaterThan(9_000);
  }

  @Test
  void weakPasswordListLoadsFromAStreamAndRejectsMissingOrEmptySources() {
    WeakPasswordList list =
        WeakPasswordList.load(
            new ByteArrayInputStream("  Secret \n\nsecond\n".getBytes(StandardCharsets.UTF_8)),
            "test");

    assertThat(list.size()).isEqualTo(2);
    assertThat(list.contains("secret")).isTrue();
    assertThat(list.contains(" SECRET ")).isTrue();
    assertThat(list.contains("absent")).isFalse();
    assertThat(list.contains(null)).isFalse();

    assertThatThrownBy(() -> WeakPasswordList.load(null, "missing"))
        .isInstanceOf(IllegalStateException.class)
        .hasMessageContaining("missing");
    assertThatThrownBy(() -> WeakPasswordList.load(new ByteArrayInputStream(new byte[0]), "empty"))
        .isInstanceOf(IllegalStateException.class)
        .hasMessageContaining("empty");
  }

  @Test
  void weakPasswordListReportsAReadFailure() {
    java.io.InputStream broken =
        new java.io.InputStream() {
          @Override
          public int read() throws java.io.IOException {
            throw new java.io.IOException("disk error");
          }
        };

    assertThatThrownBy(() -> WeakPasswordList.load(broken, "broken"))
        .isInstanceOf(IllegalStateException.class)
        .hasMessageContaining("broken");
  }

  @Test
  void weakPasswordListOfIgnoresBlanks() {
    assertThat(WeakPasswordList.of(List.of(" ", "x")).size()).isEqualTo(1);
    assertThatThrownBy(() -> WeakPasswordList.of(null)).isInstanceOf(NullPointerException.class);
  }

  @Test
  void candidateHelpersAttachContextAndHistory() {
    PasswordCandidate base = PasswordCandidate.of("Str0ng-Passw0rd!");

    assertThat(base.previousHashes()).isEmpty();
    assertThat(base.matcher()).isNull();
    PasswordCandidate withContext = base.withContext("acme", "a@b.co", "A B");
    assertThat(withContext.tenantSlug()).isEqualTo("acme");
    assertThat(withContext.email()).isEqualTo("a@b.co");
    assertThat(withContext.fullName()).isEqualTo("A B");
    PasswordCandidate withHistory = withContext.withHistory(List.of("h"), (a, b) -> true);
    assertThat(withHistory.previousHashes()).containsExactly("h");
    assertThat(withHistory.matcher()).isNotNull();
    assertThat(new PasswordCandidate("x", null, null, null, null, null).previousHashes()).isEmpty();
  }
}
