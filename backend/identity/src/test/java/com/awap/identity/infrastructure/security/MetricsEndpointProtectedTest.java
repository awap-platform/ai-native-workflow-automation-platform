package com.awap.identity.infrastructure.security;

import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.user;
import static org.springframework.security.test.web.servlet.setup.SecurityMockMvcConfigurers.springSecurity;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.content;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.awap.common.api.ErrorCode;
import com.awap.identity.IdentityApplication;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.web.context.WebApplicationContext;

/** T10-H02/N02: only the network-scoped metrics path is public; user JWTs do not scrape it. */
@SpringBootTest(
    classes = IdentityApplication.class,
    properties = {
      "awap.metrics.public=false",
      "management.endpoints.web.exposure.include=health,info,prometheus"
    })
class MetricsEndpointProtectedTest {

  @Autowired private WebApplicationContext context;

  private MockMvc mockMvc;

  @BeforeEach
  void setUp() {
    mockMvc = MockMvcBuilders.webAppContextSetup(context).apply(springSecurity()).build();
  }

  @Test
  void anAnonymousScrapeIsRejected() throws Exception {
    mockMvc
        .perform(get("/actuator/prometheus"))
        .andExpect(status().isUnauthorized())
        .andExpect(content().contentTypeCompatibleWith("application/problem+json"))
        .andExpect(jsonPath("$.code").value(ErrorCode.UNAUTHORIZED.code()))
        .andExpect(jsonPath("$.detail").value("Authentication is required."));
  }

  @Test
  void aUserJwtCannotScrapeMetrics() throws Exception {
    mockMvc
        .perform(get("/actuator/prometheus").with(user("someone").roles("TENANT_ADMIN")))
        .andExpect(status().isForbidden())
        .andExpect(content().contentTypeCompatibleWith("application/problem+json"))
        .andExpect(jsonPath("$.code").value(ErrorCode.FORBIDDEN.code()))
        .andExpect(jsonPath("$.detail").value("Access denied."));
  }
}
