package com.awap.identity.interfaces.api;

import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.awap.identity.IdentityApplication;
import com.awap.identity.application.TenantService;
import com.awap.identity.application.TenantSignupService;
import com.awap.identity.interfaces.dto.TenantResponse;
import com.awap.identity.interfaces.dto.TenantSignupResponse;
import java.time.Instant;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.http.MediaType;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.web.context.WebApplicationContext;

@SpringBootTest(classes = IdentityApplication.class)
class TenantControllerWebMvcTest {

  @Autowired private WebApplicationContext context;
  @MockitoBean private TenantService tenantService;
  @MockitoBean private TenantSignupService signupService;

  @Test
  void signupReturns202WithAPendingTenant() throws Exception {
    UUID tenantId = UUID.randomUUID();
    when(signupService.request(any(), anyString(), any()))
        .thenReturn(
            new TenantSignupResponse(
                tenantId,
                "acme",
                "Acme",
                "FREE",
                false,
                "PENDING_VERIFICATION",
                10,
                5,
                100,
                Instant.parse("2026-12-06T10:00:00Z")));

    MockMvc mockMvc = MockMvcBuilders.webAppContextSetup(context).build();
    mockMvc
        .perform(
            post("/api/v1/tenants")
                .contentType(MediaType.APPLICATION_JSON)
                .content(
                    "{\"slug\":\"acme\",\"name\":\"Acme\",\"adminEmail\":\"a@b.c\","
                        + "\"adminPassword\":\"Str0ng-Passw0rd!\","
                        + "\"adminFullName\":\"Admin\"}"))
        .andExpect(status().isAccepted())
        .andExpect(jsonPath("$.status").value("PENDING_VERIFICATION"))
        .andExpect(jsonPath("$.verificationExpiresAt").exists());
  }

  @Test
  void signupForwardsTheProofOfWorkHeader() throws Exception {
    when(signupService.request(any(), anyString(), any()))
        .thenReturn(
            new TenantSignupResponse(
                UUID.randomUUID(),
                "acme",
                "Acme",
                "FREE",
                false,
                "PENDING_VERIFICATION",
                10,
                5,
                100,
                Instant.now()));

    MockMvc mockMvc = MockMvcBuilders.webAppContextSetup(context).build();
    mockMvc
        .perform(
            post("/api/v1/tenants")
                .header("X-Awap-Signup-Proof", "nonce-1")
                .contentType(MediaType.APPLICATION_JSON)
                .content(
                    "{\"slug\":\"acme\",\"name\":\"Acme\",\"adminEmail\":\"a@b.c\","
                        + "\"adminPassword\":\"Str0ng-Passw0rd!\","
                        + "\"adminFullName\":\"Admin\"}"))
        .andExpect(status().isAccepted());

    verify(signupService).request(any(), anyString(), org.mockito.ArgumentMatchers.eq("nonce-1"));
  }

  @Test
  void verificationActivatesTheTenant() throws Exception {
    UUID tenantId = UUID.randomUUID();
    when(signupService.verify("token-1"))
        .thenReturn(new TenantResponse(tenantId, "acme", "Acme", "FREE", 10, 5, 100, true));

    MockMvc mockMvc = MockMvcBuilders.webAppContextSetup(context).build();
    mockMvc
        .perform(get("/api/v1/tenants/signup/verify").param("token", "token-1"))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.active").value(true));
  }

  @Test
  void resendAnswers202() throws Exception {
    when(signupService.resend("acme", "a@b.c"))
        .thenReturn(
            new TenantSignupResponse(
                UUID.randomUUID(),
                "acme",
                "Acme",
                "FREE",
                false,
                "PENDING_VERIFICATION",
                10,
                5,
                100,
                Instant.now()));

    MockMvc mockMvc = MockMvcBuilders.webAppContextSetup(context).build();
    mockMvc
        .perform(
            post("/api/v1/tenants/signup/resend")
                .contentType(MediaType.APPLICATION_JSON)
                .content("{\"slug\":\"acme\",\"email\":\"a@b.c\"}"))
        .andExpect(status().isAccepted())
        .andExpect(jsonPath("$.status").value("PENDING_VERIFICATION"));
  }

  @Test
  void signupWithoutVerificationKeepsTheCreatedContract() throws Exception {
    when(signupService.request(any(), anyString(), any()))
        .thenReturn(
            new TenantSignupResponse(
                UUID.randomUUID(), "acme", "Acme", "FREE", true, "ACTIVE", 100, 50, 1000, null));

    MockMvc mockMvc = MockMvcBuilders.webAppContextSetup(context).build();
    mockMvc
        .perform(
            post("/api/v1/tenants")
                .contentType(MediaType.APPLICATION_JSON)
                .content(
                    "{\"slug\":\"acme\",\"name\":\"Acme\",\"adminEmail\":\"a@b.c\","
                        + "\"adminPassword\":\"Str0ng-Passw0rd!\","
                        + "\"adminFullName\":\"Admin\"}"))
        .andExpect(status().isCreated())
        .andExpect(jsonPath("$.active").value(true))
        .andExpect(jsonPath("$.plan").value("FREE"));
  }

  @Test
  void signupRejectsAWeakPasswordWithAFieldViolation() throws Exception {
    MockMvc mockMvc = MockMvcBuilders.webAppContextSetup(context).build();
    mockMvc
        .perform(
            post("/api/v1/tenants")
                .contentType(MediaType.APPLICATION_JSON)
                .content(
                    "{\"slug\":\"acme\",\"name\":\"Acme\",\"adminEmail\":\"a@b.c\","
                        + "\"adminPassword\":\"123456\",\"adminFullName\":\"Admin\"}"))
        .andExpect(status().isBadRequest())
        .andExpect(jsonPath("$.errors[0].field").value("adminPassword"));
  }
}
