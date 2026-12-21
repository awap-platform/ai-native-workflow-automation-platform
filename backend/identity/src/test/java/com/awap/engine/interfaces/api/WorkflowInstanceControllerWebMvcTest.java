package com.awap.engine.interfaces.api;

import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.when;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.csrf;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.user;
import static org.springframework.security.test.web.servlet.setup.SecurityMockMvcConfigurers.springSecurity;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.awap.engine.application.WorkflowEngineService;
import com.awap.engine.application.WorkflowStartResult;
import com.awap.engine.interfaces.dto.StartWorkflowRequest;
import com.awap.engine.interfaces.dto.WorkflowInstanceResponse;
import com.awap.identity.IdentityApplication;
import com.awap.identity.infrastructure.security.TenantContext;
import java.util.List;
import java.util.UUID;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.http.MediaType;
import org.springframework.security.core.authority.SimpleGrantedAuthority;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.web.context.WebApplicationContext;

@SpringBootTest(classes = IdentityApplication.class)
class WorkflowInstanceControllerWebMvcTest {

  @Autowired private WebApplicationContext context;
  @MockitoBean private WorkflowEngineService engineService;

  private MockMvc mockMvc;

  @BeforeEach
  void setUp() {
    mockMvc = MockMvcBuilders.webAppContextSetup(context).apply(springSecurity()).build();
    TenantContext.set(UUID.randomUUID(), UUID.randomUUID(), "MANAGER");
  }

  @AfterEach
  void tearDown() {
    TenantContext.clear();
  }

  @Test
  void listRequiresInstanceRead() throws Exception {
    when(engineService.list(any(UUID.class))).thenReturn(List.of());
    mockMvc
        .perform(
            get("/api/v1/workflow-instances")
                .with(user("u").authorities(new SimpleGrantedAuthority("INSTANCE_READ"))))
        .andExpect(status().isOk());
  }

  @Test
  void listUnauthenticatedReturns401() throws Exception {
    mockMvc.perform(get("/api/v1/workflow-instances")).andExpect(status().isUnauthorized());
  }

  @Test
  void startReturnsCreatedForANewInstance() throws Exception {
    UUID definitionId = UUID.randomUUID();
    when(engineService.start(any(UUID.class), any(StartWorkflowRequest.class)))
        .thenReturn(
            WorkflowStartResult.created(
                new WorkflowInstanceResponse(
                    UUID.randomUUID(),
                    UUID.randomUUID(),
                    definitionId,
                    1,
                    "STARTED",
                    "{}",
                    null,
                    null,
                    null,
                    null,
                    java.time.Instant.parse("2026-06-01T09:00:00Z"),
                    3600L,
                    java.util.List.of(300L),
                    null)));
    mockMvc
        .perform(
            post("/api/v1/workflow-instances")
                .with(user("u").authorities(new SimpleGrantedAuthority("INSTANCE_MANAGE")))
                .with(csrf())
                .contentType(MediaType.APPLICATION_JSON)
                .content("{\"workflowDefinitionId\":\"" + definitionId + "\"}"))
        .andExpect(status().isCreated())
        .andExpect(jsonPath("$.slaDeadlineAt").value("2026-06-01T09:00:00Z"))
        .andExpect(jsonPath("$.slaTargetSeconds").value(3600))
        .andExpect(jsonPath("$.slaWarningOffsetsSeconds[0]").value(300))
        .andExpect(jsonPath("$.slaPausedAt").doesNotExist());
  }

  @Test
  void startReturnsOkForAReplayedInstance() throws Exception {
    UUID definitionId = UUID.randomUUID();
    when(engineService.start(any(UUID.class), any(StartWorkflowRequest.class)))
        .thenReturn(
            WorkflowStartResult.replayed(
                new WorkflowInstanceResponse(
                    UUID.randomUUID(),
                    UUID.randomUUID(),
                    definitionId,
                    1,
                    "RUNNING",
                    "{}",
                    "key-1",
                    null,
                    null,
                    null,
                    null,
                    null,
                    null,
                    null)));
    mockMvc
        .perform(
            post("/api/v1/workflow-instances")
                .with(user("u").authorities(new SimpleGrantedAuthority("INSTANCE_MANAGE")))
                .with(csrf())
                .contentType(MediaType.APPLICATION_JSON)
                .content(
                    "{\"workflowDefinitionId\":\""
                        + definitionId
                        + "\",\"idempotencyKey\":\"key-1\",\"contextJson\":\"{}\"}"))
        .andExpect(status().isOk());
  }
}
