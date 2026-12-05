package com.awap.identity.interfaces.api;

import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.awap.identity.application.PasswordPolicyService;
import com.awap.identity.domain.PasswordPolicy;
import org.junit.jupiter.api.Test;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;

/** The published policy document (issue #422, T23-H07). */
class PasswordPolicyControllerTest {

  private final PasswordPolicyService service = mock(PasswordPolicyService.class);
  private final MockMvc mockMvc =
      MockMvcBuilders.standaloneSetup(new PasswordPolicyController(service)).build();

  @Test
  void returnsTheSameRulesTheValidatorEnforces() throws Exception {
    when(service.rules()).thenReturn(PasswordPolicy.defaultPolicy().rules());

    mockMvc
        .perform(get("/api/v1/auth/password-policy"))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.minLength").value(PasswordPolicy.MIN_LENGTH))
        .andExpect(jsonPath("$.maxLength").value(PasswordPolicy.MAX_LENGTH))
        .andExpect(jsonPath("$.minClasses").value(PasswordPolicy.MIN_CLASSES))
        .andExpect(jsonPath("$.passphraseMinLength").value(PasswordPolicy.PASSPHRASE_MIN_LENGTH))
        .andExpect(jsonPath("$.historyDepth").value(PasswordPolicy.HISTORY_DEPTH))
        .andExpect(jsonPath("$.weakPasswordCount").value(org.hamcrest.Matchers.greaterThan(9000)))
        .andExpect(jsonPath("$.rules[0].code").value("password.blank"))
        .andExpect(jsonPath("$.rules[0].message").isNotEmpty());
  }
}
