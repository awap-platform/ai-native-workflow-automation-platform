package com.awap.identity.application;

import com.awap.common.api.AwapValidationException;
import com.awap.common.api.ProblemDetails;
import com.awap.identity.domain.PasswordCandidate;
import com.awap.identity.domain.PasswordPolicy;
import com.awap.identity.domain.PasswordRule;
import java.util.List;
import java.util.UUID;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.stereotype.Service;

/**
 * Applies the server-side password policy to a use case (issue #422).
 *
 * <p>Single enforcement point for account creation and invitation acceptance: it builds the {@link
 * PasswordCandidate}, adds the account's recent hashes, and turns every violated {@link
 * PasswordRule} into one {@code ProblemDetails.errors[]} entry named after the request field. Rules
 * are evaluated before any hashing happens, so a rejected password never costs a hash.
 *
 * <p>Rejections are logged with the rule code, the field and the account identifiers — never with
 * the password or a fragment of it.
 */
@Service
public class PasswordPolicyService {

  private static final Logger LOGGER = LoggerFactory.getLogger(PasswordPolicyService.class);

  private final PasswordPolicy policy;
  private final PasswordHistoryService history;
  private final PasswordEncoder passwordEncoder;

  /** Production constructor: the shared policy, the history store and the encoder. */
  @org.springframework.beans.factory.annotation.Autowired
  public PasswordPolicyService(PasswordHistoryService history, PasswordEncoder passwordEncoder) {
    this(PasswordPolicy.defaultPolicy(), history, passwordEncoder);
  }

  PasswordPolicyService(
      PasswordPolicy policy, PasswordHistoryService history, PasswordEncoder passwordEncoder) {
    this.policy = policy;
    this.history = history;
    this.passwordEncoder = passwordEncoder;
  }

  /**
   * Throws {@link AwapValidationException} with field violations when the password breaks a rule.
   *
   * @param field request field name reported in {@code errors[].field}
   * @param tenantId tenant of the account, null for a brand new tenant
   * @param userId existing account whose history applies, null for a new account
   */
  public void enforce(
      String field,
      String password,
      UUID tenantId,
      UUID userId,
      String tenantSlug,
      String email,
      String fullName) {
    PasswordCandidate candidate =
        new PasswordCandidate(password, tenantSlug, email, fullName, List.of(), null);
    if (userId != null) {
      candidate =
          candidate.withHistory(history.recentHashes(tenantId, userId), passwordEncoder::matches);
    }
    List<PasswordRule> violations = policy.evaluate(candidate);
    if (violations.isEmpty()) {
      return;
    }
    logRejection(field, violations, tenantId, userId);
    throw new AwapValidationException(
        "The password does not meet the password policy.",
        violations.stream()
            .map(rule -> new ProblemDetails.FieldViolation(field, rule.message(), rule.code()))
            .toList());
  }

  /** Remembers an accepted password so it cannot be reused immediately. */
  public void remember(UUID tenantId, UUID userId, String passwordHash) {
    history.record(tenantId, userId, passwordHash);
  }

  /** The published rule set behind {@code GET /api/v1/auth/password-policy}. */
  public PasswordPolicy.Rules rules() {
    return policy.rules();
  }

  private static void logRejection(
      String field, List<PasswordRule> violations, UUID tenantId, UUID userId) {
    for (PasswordRule rule : violations) {
      LOGGER.info(
          "Password policy rejection: rule={} field={} tenantId={} userId={}",
          rule.code(),
          field,
          tenantId,
          userId);
    }
  }
}
