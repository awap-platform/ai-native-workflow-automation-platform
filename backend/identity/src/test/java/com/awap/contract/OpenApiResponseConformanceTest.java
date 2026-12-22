package com.awap.contract;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.nullable;
import static org.mockito.Mockito.when;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.csrf;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.user;
import static org.springframework.security.test.web.servlet.setup.SecurityMockMvcConfigurers.springSecurity;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.content;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.atlassian.oai.validator.OpenApiInteractionValidator;
import com.atlassian.oai.validator.model.Request;
import com.atlassian.oai.validator.model.SimpleResponse;
import com.atlassian.oai.validator.report.ValidationReport;
import com.awap.analytics.application.SlaMonthlyReportService;
import com.awap.analytics.domain.SlaMonthlyReport;
import com.awap.common.api.AwapException;
import com.awap.common.api.ErrorCode;
import com.awap.identity.IdentityApplication;
import com.awap.identity.application.AuthService;
import com.awap.identity.application.TokenPair;
import com.awap.identity.infrastructure.security.TenantContext;
import com.awap.incident.application.IncidentService;
import com.awap.incident.domain.Incident;
import com.awap.incident.domain.IncidentClassification;
import com.awap.incident.domain.IncidentEvent;
import com.awap.incident.domain.IncidentEventType;
import com.awap.incident.domain.IncidentImpact;
import com.awap.incident.domain.IncidentSeverity;
import com.awap.incident.domain.IncidentSlaPolicy;
import com.awap.notification.application.SlaContactPolicyService;
import com.awap.notification.domain.SlaContactPolicy;
import com.awap.task.application.TaskCollaborationService;
import com.awap.task.application.TaskService;
import com.awap.task.interfaces.dto.TaskResponse;
import com.awap.workflow.application.WorkflowDefinitionService;
import com.awap.workflow.application.WorkflowExpressionValidationService;
import com.awap.workflow.interfaces.dto.WorkflowDefinitionResponse;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.time.YearMonth;
import java.util.List;
import java.util.UUID;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.security.core.authority.SimpleGrantedAuthority;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.web.context.WebApplicationContext;

/**
 * Response-conformance contract test (issue #412).
 *
 * <p>Runs real controller responses through {@link OpenApiInteractionValidator} against {@code
 * docs/openapi/awap-openapi.yaml}. The Pact consumer/provider flow stays in place; this test covers
 * the schema side of the same contract.
 */
@SpringBootTest(classes = IdentityApplication.class)
class OpenApiResponseConformanceTest {

  private static final Path SPEC =
      Path.of("..", "..", "docs", "openapi", "awap-openapi.yaml").normalize();

  private static final OpenApiInteractionValidator VALIDATOR = buildValidator();

  private static OpenApiInteractionValidator buildValidator() {
    assertTrue(
        Files.exists(SPEC),
        () -> "OpenAPI contract not found at " + SPEC.toAbsolutePath().normalize());
    return OpenApiInteractionValidator.createFor(SPEC.toString()).build();
  }

  @Autowired private WebApplicationContext context;
  @MockitoBean private AuthService authService;
  @MockitoBean private TaskService taskService;
  @MockitoBean private TaskCollaborationService collaborationService;
  @MockitoBean private WorkflowDefinitionService workflowDefinitionService;
  @MockitoBean private WorkflowExpressionValidationService expressionValidationService;
  @MockitoBean private SlaMonthlyReportService slaMonthlyReportService;
  @MockitoBean private IncidentService incidentService;
  @MockitoBean private SlaContactPolicyService slaContactPolicyService;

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
  void loginResponseConformsToTheContract() throws Exception {
    when(authService.login(anyString(), anyString(), anyString()))
        .thenReturn(new TokenPair("access", "refresh", 900L));

    MvcResult result =
        mockMvc
            .perform(
                post("/api/v1/auth/login")
                    .with(csrf())
                    .contentType(MediaType.APPLICATION_JSON)
                    .content("{\"tenantSlug\":\"acme\",\"email\":\"a@b.c\",\"password\":\"pw\"}"))
            .andExpect(status().isOk())
            .andReturn();

    assertConforms(result, "/api/v1/auth/login", Request.Method.POST);
  }

  @Test
  void rejectedLoginConformsToTheProblemDetailsContract() throws Exception {
    when(authService.login(anyString(), anyString(), anyString()))
        .thenThrow(
            new AwapException(
                ErrorCode.INVALID_CREDENTIALS, HttpStatus.UNAUTHORIZED, "Invalid credentials."));

    MvcResult result =
        mockMvc
            .perform(
                post("/api/v1/auth/login")
                    .with(csrf())
                    .contentType(MediaType.APPLICATION_JSON)
                    .content("{\"tenantSlug\":\"acme\",\"email\":\"a@b.c\",\"password\":\"bad\"}"))
            .andExpect(status().isUnauthorized())
            .andReturn();

    assertConforms(result, "/api/v1/auth/login", Request.Method.POST);
  }

  @Test
  void unauthenticatedRequestConformsToTheProblemDetailsContract() throws Exception {
    MvcResult result =
        mockMvc.perform(get("/api/v1/tasks")).andExpect(status().isUnauthorized()).andReturn();

    assertConforms(result, "/api/v1/tasks", Request.Method.GET);
  }

  @Test
  void filterLevelAccessDenialReturnsProblemDetails() throws Exception {
    mockMvc
        .perform(
            get("/actuator/prometheus")
                .with(user("u").authorities(new SimpleGrantedAuthority("TENANT_ADMIN"))))
        .andExpect(status().isForbidden())
        .andExpect(content().contentTypeCompatibleWith("application/problem+json"))
        .andExpect(jsonPath("$.code").value(ErrorCode.FORBIDDEN.code()))
        .andExpect(
            jsonPath("$.type").value("https://awap.dev/errors/" + ErrorCode.FORBIDDEN.code()))
        .andExpect(jsonPath("$.detail").value("Access denied."));
  }

  @Test
  void validationFailureResponseConformsToTheProblemDetailsContract() throws Exception {
    MvcResult result =
        mockMvc
            .perform(
                post("/api/v1/organizations/companies")
                    .with(csrf())
                    .contentType(MediaType.APPLICATION_JSON)
                    .content("{}")
                    .with(user("u").authorities(new SimpleGrantedAuthority("USER_MANAGE"))))
            .andExpect(status().isBadRequest())
            .andExpect(jsonPath("$.errors[0].field").value("name"))
            .andExpect(jsonPath("$.errors[0].message").value("name is required"))
            .andReturn();

    assertConforms(result, "/api/v1/organizations/companies", Request.Method.POST);
  }

  @Test
  void listTasksResponseConformsToTheContract() throws Exception {
    when(taskService.list(any(UUID.class), any(UUID.class), anyString()))
        .thenReturn(List.of(task()));

    MvcResult result =
        mockMvc
            .perform(
                get("/api/v1/tasks")
                    .with(user("u").authorities(new SimpleGrantedAuthority("TASK_MANAGE"))))
            .andExpect(status().isOk())
            .andReturn();

    assertConforms(result, "/api/v1/tasks", Request.Method.GET);
  }

  @Test
  void approveTaskResponseConformsToTheContract() throws Exception {
    TaskResponse task = task();
    when(taskService.approve(
            any(UUID.class), eq(task.id()), any(UUID.class), anyString(), nullable(String.class)))
        .thenReturn(task);

    MvcResult result =
        mockMvc
            .perform(
                post("/api/v1/tasks/{id}/approve", task.id())
                    .with(csrf())
                    .contentType(MediaType.APPLICATION_JSON)
                    .content("{}")
                    .with(user("u").authorities(new SimpleGrantedAuthority("TASK_APPROVE"))))
            .andExpect(status().isOk())
            .andReturn();

    assertConforms(result, "/api/v1/tasks/{id}/approve", Request.Method.POST);
  }

  @Test
  void forbiddenTaskDecisionConformsToTheProblemDetailsContract() throws Exception {
    UUID taskId = UUID.randomUUID();

    MvcResult result =
        mockMvc
            .perform(
                post("/api/v1/tasks/{id}/approve", taskId)
                    .with(csrf())
                    .contentType(MediaType.APPLICATION_JSON)
                    .content("{}")
                    .with(user("u").authorities(new SimpleGrantedAuthority("TASK_MANAGE"))))
            .andExpect(status().isForbidden())
            .andReturn();

    assertConforms(result, "/api/v1/tasks/{id}/approve", Request.Method.POST);
  }

  @Test
  void listWorkflowDefinitionsResponseConformsToTheContract() throws Exception {
    WorkflowDefinitionResponse definition =
        new WorkflowDefinitionResponse(
            UUID.randomUUID(),
            UUID.randomUUID(),
            "Approval",
            null,
            "DRAFT",
            1,
            Instant.now(),
            Instant.now(),
            UUID.randomUUID(),
            null);
    when(workflowDefinitionService.list(any(UUID.class))).thenReturn(List.of(definition));

    MvcResult result =
        mockMvc
            .perform(
                get("/api/v1/workflow-definitions")
                    .with(user("u").authorities(new SimpleGrantedAuthority("INSTANCE_READ"))))
            .andExpect(status().isOk())
            .andReturn();

    assertConforms(result, "/api/v1/workflow-definitions", Request.Method.GET);
  }

  @Test
  void slaMonthlyReportDownloadConformsToTheContract() throws Exception {
    UUID tenant = UUID.randomUUID();
    UUID user = UUID.randomUUID();
    TenantContext.set(tenant, user, "MANAGER");
    SlaMonthlyReport report =
        new SlaMonthlyReport(
            UUID.randomUUID(),
            tenant,
            "2026-06",
            Instant.parse("2026-06-01T00:00:00Z"),
            Instant.parse("2026-07-01T00:00:00Z"),
            Instant.parse("2026-07-01T01:15:00Z"),
            new SlaMonthlyReport.Totals(3, 2, 1),
            0.3333,
            List.of(new SlaMonthlyReport.SourceBreakdown("TASK", 3, 2, 1)),
            List.of(new SlaMonthlyReport.TopProcess(UUID.randomUUID(), 1)));
    when(slaMonthlyReportService.parseMonth("2026-06")).thenReturn(YearMonth.of(2026, 6));
    when(slaMonthlyReportService.require(tenant, YearMonth.of(2026, 6))).thenReturn(report);

    MvcResult result =
        mockMvc
            .perform(
                get("/api/v1/analytics/sla-monthly-reports/2026-06")
                    .with(user("u").authorities(new SimpleGrantedAuthority("INSTANCE_READ"))))
            .andExpect(status().isOk())
            .andReturn();

    assertConforms(result, "/api/v1/analytics/sla-monthly-reports/{month}", Request.Method.GET);
  }

  @Test
  void incidentCreationResponseConformsToTheContract() throws Exception {
    UUID tenant = UUID.randomUUID();
    UUID actor = UUID.randomUUID();
    TenantContext.set(tenant, actor, "TENANT_ADMIN");
    Instant now = Instant.parse("2026-06-12T10:00:00Z");
    Incident incident =
        Incident.open(
            tenant,
            "Tenant outage",
            null,
            new IncidentClassification.Result(
                IncidentSeverity.SEV1, IncidentSeverity.SEV1, false, null),
            java.util.Set.of(IncidentImpact.TENANT_WIDE_OUTAGE),
            new IncidentSlaPolicy.Deadlines(
                Instant.parse("2026-06-12T10:15:00Z"), Instant.parse("2026-06-12T14:00:00Z")),
            actor,
            now);
    when(incidentService.create(any(), any(), any(), any(), any(), any(), any()))
        .thenReturn(incident);
    when(incidentService.timeline(any(), any()))
        .thenReturn(
            List.of(
                IncidentEvent.of(
                    tenant, incident.id(), IncidentEventType.OPENED, actor, "severity=SEV1", now)));

    MvcResult result =
        mockMvc
            .perform(
                post("/api/v1/incidents")
                    .with(csrf())
                    .contentType(MediaType.APPLICATION_JSON)
                    .content("{\"title\":\"Tenant outage\",\"impact\":[\"TENANT_WIDE_OUTAGE\"]}")
                    .with(user("u").authorities(new SimpleGrantedAuthority("USER_MANAGE"))))
            .andExpect(status().isCreated())
            .andReturn();

    assertConforms(result, "/api/v1/incidents", Request.Method.POST);
  }

  @Test
  void slaContactPolicyResponseConformsToTheContract() throws Exception {
    UUID tenant = UUID.randomUUID();
    UUID user = UUID.randomUUID();
    TenantContext.set(tenant, user, "TENANT_ADMIN");
    when(slaContactPolicyService.get(tenant))
        .thenReturn(new SlaContactPolicy(tenant, List.of(), null, null, Instant.EPOCH));

    MvcResult result =
        mockMvc
            .perform(
                get("/api/v1/admin/sla-contact-policy")
                    .with(user("u").authorities(new SimpleGrantedAuthority("USER_MANAGE"))))
            .andExpect(status().isOk())
            .andReturn();

    assertConforms(result, "/api/v1/admin/sla-contact-policy", Request.Method.GET);
  }

  private static void assertConforms(MvcResult result, String path, Request.Method method)
      throws Exception {
    String contentType = result.getResponse().getContentType();
    String mediaType =
        contentType == null ? MediaType.APPLICATION_JSON_VALUE : contentType.split(";", 2)[0];
    SimpleResponse response =
        new SimpleResponse.Builder(result.getResponse().getStatus())
            .withContentType(mediaType)
            .withBody(result.getResponse().getContentAsString())
            .build();
    ValidationReport report = VALIDATOR.validateResponse(path, method, response);
    assertFalse(report.hasErrors(), () -> method + " " + path + " does not conform: " + report);
  }

  private static TaskResponse task() {
    Instant now = Instant.now();
    return new TaskResponse(
        UUID.randomUUID(),
        UUID.randomUUID(),
        null,
        "Review",
        null,
        UUID.randomUUID(),
        "ASSIGNED",
        0L,
        null,
        "GENERIC",
        false,
        null,
        now,
        now,
        null);
  }
}
