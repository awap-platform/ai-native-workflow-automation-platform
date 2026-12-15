package com.awap.identity.interfaces.api;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.awap.common.api.AwapException;
import com.awap.identity.application.SsoProviderService;
import com.awap.identity.infrastructure.security.TenantContext;
import com.awap.identity.interfaces.dto.SsoProviderRequest;
import com.awap.identity.interfaces.dto.SsoProviderResponse;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpStatus;

class SsoProviderAdminControllerTest {

  private static final UUID TENANT = UUID.randomUUID();
  private static final UUID ACTOR = UUID.randomUUID();
  private static final UUID PROVIDER = UUID.randomUUID();

  private final SsoProviderService service = mock(SsoProviderService.class);
  private final SsoProviderAdminController controller = new SsoProviderAdminController(service);

  @AfterEach
  void clearContext() {
    TenantContext.clear();
  }

  private static SsoProviderResponse response() {
    return new SsoProviderResponse(
        PROVIDER,
        "OIDC",
        "Corp IdP",
        true,
        "https://idp.test",
        "https://idp.test/a",
        "https://idp.test/t",
        "https://idp.test/j",
        "",
        "client",
        "REF",
        "roles",
        Map.of(),
        "EMPLOYEE",
        "",
        "",
        "",
        Instant.now(),
        Instant.now());
  }

  private static SsoProviderRequest request() {
    return new SsoProviderRequest(
        "OIDC",
        "Corp IdP",
        true,
        "https://idp.test",
        "https://idp.test/a",
        "https://idp.test/t",
        "https://idp.test/j",
        "",
        "client",
        "REF",
        "roles",
        Map.of(),
        "EMPLOYEE",
        null,
        null,
        null);
  }

  @Test
  void listCreateUpdateAndDeleteDelegateWithTheCallerScope() {
    TenantContext.set(TENANT, ACTOR, "TENANT_ADMIN");
    when(service.list(TENANT)).thenReturn(List.of(response()));
    when(service.create(TENANT, ACTOR, request())).thenAnswer(invocation -> response());
    when(service.update(TENANT, ACTOR, PROVIDER, request())).thenAnswer(invocation -> response());

    assertThat(controller.list().getBody()).hasSize(1);
    assertThat(controller.create(request()).getStatusCode()).isEqualTo(HttpStatus.CREATED);
    assertThat(controller.update(PROVIDER, request()).getBody().id()).isEqualTo(PROVIDER);
    controller.delete(PROVIDER);
    verify(service).delete(TENANT, ACTOR, PROVIDER);
  }

  @Test
  void everyRouteRejectsAnUnauthenticatedCaller() {
    assertThatThrownBy(() -> controller.list()).isInstanceOf(AwapException.class);
    assertThatThrownBy(() -> controller.create(request())).isInstanceOf(AwapException.class);
    assertThatThrownBy(() -> controller.update(PROVIDER, request()))
        .isInstanceOf(AwapException.class);
    assertThatThrownBy(() -> controller.delete(PROVIDER)).isInstanceOf(AwapException.class);
  }
}
