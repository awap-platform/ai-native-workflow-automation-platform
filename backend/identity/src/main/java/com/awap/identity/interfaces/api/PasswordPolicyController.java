package com.awap.identity.interfaces.api;

import com.awap.identity.application.PasswordPolicyService;
import com.awap.identity.interfaces.dto.PasswordPolicyResponse;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

/**
 * Publishes the password policy so the UI and the API enforce one rule set (issue #422).
 *
 * <p>The endpoint is public on purpose: it is read before an account exists (tenant registration
 * and invitation acceptance) and it contains no tenant data.
 */
@RestController
@RequestMapping("/api/v1/auth/password-policy")
public class PasswordPolicyController {

  private final PasswordPolicyService passwordPolicyService;

  public PasswordPolicyController(PasswordPolicyService passwordPolicyService) {
    this.passwordPolicyService = passwordPolicyService;
  }

  /** The active rules, the length/class thresholds and the size of the weak-password list. */
  @GetMapping
  public PasswordPolicyResponse passwordPolicy() {
    return PasswordPolicyResponse.from(passwordPolicyService.rules());
  }
}
