package com.awap.identity.application;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import com.awap.common.api.AwapException;
import com.awap.identity.infrastructure.security.AdminScopeSession;
import com.awap.identity.interfaces.dto.AdminAuditPageResponse;
import com.awap.organization.domain.AuditScope;
import com.awap.organization.domain.OrganizationAuditEvent;
import com.awap.organization.infrastructure.OrganizationAuditEventRepository;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.function.Supplier;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.data.domain.Pageable;
import org.springframework.http.HttpStatus;

/** The platform trail reader: paging, caps, export and the role gate (issue #534). */
class PlatformAuditReaderTest {

  private final OrganizationAuditEventRepository repository =
      mock(OrganizationAuditEventRepository.class);
  private final AdminScopeSession adminScopeSession = mock(AdminScopeSession.class);
  private final PlatformAuditReader reader = new PlatformAuditReader(repository, adminScopeSession);

  private void runAsAdmin() {
    when(adminScopeSession.asAdmin(any()))
        .thenAnswer(invocation -> ((Supplier<?>) invocation.getArgument(0)).get());
  }

  private static OrganizationAuditEvent event() {
    return new OrganizationAuditEvent(
        UUID.randomUUID(),
        "TENANT",
        UUID.randomUUID(),
        "TENANT_SIGNUP_REJECTED",
        null,
        "reason=duplicate_slug",
        null);
  }

  @Test
  void theFirstPageNeedsNoCursor() {
    runAsAdmin();
    when(repository.firstPageByScope(eq(AuditScope.PLATFORM), any())).thenReturn(List.of(event()));

    AdminAuditPageResponse page = reader.page("TENANT_ADMIN", null, 25);

    assertThat(page.items()).hasSize(1);
    assertThat(page.items().get(0).action()).isEqualTo("TENANT_SIGNUP_REJECTED");
    assertThat(page.items().get(0).scope()).isEqualTo(AuditScope.TENANT);
    assertThat(page.hasMore()).isFalse();
    assertThat(page.nextCursor()).isNull();
  }

  @Test
  void aCursorResumesStrictlyOlderThanTheLastRow() {
    runAsAdmin();
    UUID id = UUID.randomUUID();
    Instant createdAt = Instant.parse("2026-12-01T10:00:00Z");
    when(repository.pageBeforeByScope(eq(AuditScope.PLATFORM), any(), any(), any()))
        .thenReturn(List.of(event()));

    AdminAuditPageResponse page =
        reader.page("TENANT_ADMIN", AuditCursor.encode(createdAt, id), 25);

    ArgumentCaptor<Instant> before = ArgumentCaptor.forClass(Instant.class);
    ArgumentCaptor<UUID> beforeId = ArgumentCaptor.forClass(UUID.class);
    verify(repository)
        .pageBeforeByScope(eq(AuditScope.PLATFORM), before.capture(), beforeId.capture(), any());
    assertThat(before.getValue()).isEqualTo(createdAt);
    assertThat(beforeId.getValue()).isEqualTo(id);
    assertThat(page.items()).hasSize(1);
  }

  @Test
  void aFullPageYieldsTheNextCursorAndDropsTheExtraRow() {
    runAsAdmin();
    List<OrganizationAuditEvent> rows = new ArrayList<>();
    for (int index = 0; index < 3; index++) {
      rows.add(event());
    }
    when(repository.firstPageByScope(eq(AuditScope.PLATFORM), any())).thenReturn(rows);

    AdminAuditPageResponse page = reader.page("SYSTEM_ADMIN", "", 2);

    assertThat(page.items()).hasSize(2);
    assertThat(page.hasMore()).isTrue();
    assertThat(page.nextCursor()).isNotBlank();
  }

  @Test
  void anEmptyTrailIsAnEmptyPageNotAnError() {
    runAsAdmin();
    when(repository.firstPageByScope(eq(AuditScope.PLATFORM), any())).thenReturn(List.of());

    AdminAuditPageResponse page = reader.page("TENANT_ADMIN", null, 10);

    assertThat(page.items()).isEmpty();
    assertThat(page.hasMore()).isFalse();
    assertThat(page.nextCursor()).isNull();
  }

  @Test
  void aPageSizeOutsideTheBoundIsAClientError() {
    assertThatThrownBy(() -> reader.page("TENANT_ADMIN", null, 0))
        .isInstanceOf(AwapException.class)
        .satisfies(
            ex -> assertThat(((AwapException) ex).status()).isEqualTo(HttpStatus.BAD_REQUEST));
    assertThatThrownBy(() -> reader.page("TENANT_ADMIN", null, 101))
        .isInstanceOf(AwapException.class);
  }

  @Test
  void aCallerWithoutAnAdminRoleNeverReachesTheDatabase() {
    assertThatThrownBy(() -> reader.page("EMPLOYEE", null, 10))
        .isInstanceOf(AwapException.class)
        .hasMessageContaining("Only tenant admins");
    assertThatThrownBy(() -> reader.export("EMPLOYEE", null, null))
        .isInstanceOf(AwapException.class);
    verifyNoInteractions(adminScopeSession);
    verifyNoInteractions(repository);
  }

  @Test
  void anUnknownRoleIsTreatedAsNoRole() {
    assertThatThrownBy(() -> reader.page("WIZARD", null, 10))
        .isInstanceOf(AwapException.class)
        .hasMessageContaining("A tenant admin role is required");
  }

  @Test
  void theExportDefaultsToTheLastSevenDays() {
    runAsAdmin();
    when(repository.exportWindowByScope(eq(AuditScope.PLATFORM), any(), any(), any()))
        .thenReturn(List.of(event()));

    AuditExport export = reader.export("TENANT_ADMIN", null, LocalDate.of(2026, 12, 11));

    ArgumentCaptor<Instant> from = ArgumentCaptor.forClass(Instant.class);
    ArgumentCaptor<Instant> to = ArgumentCaptor.forClass(Instant.class);
    verify(repository)
        .exportWindowByScope(eq(AuditScope.PLATFORM), from.capture(), to.capture(), any());
    assertThat(from.getValue())
        .isEqualTo(LocalDate.of(2026, 12, 5).atStartOfDay(ZoneOffset.UTC).toInstant());
    assertThat(to.getValue())
        .isEqualTo(LocalDate.of(2026, 12, 12).atStartOfDay(ZoneOffset.UTC).toInstant());
    assertThat(export.truncated()).isFalse();
    assertThat(new String(export.body(), StandardCharsets.UTF_8)).startsWith(AuditCsvWriter.HEADER);
  }

  @Test
  void aBackwardsWindowIsRefused() {
    assertThatThrownBy(
            () ->
                reader.export(
                    "TENANT_ADMIN", LocalDate.of(2026, 12, 11), LocalDate.of(2026, 12, 1)))
        .isInstanceOf(AwapException.class)
        .hasMessageContaining("from must not be after to");
  }

  @Test
  void theExportIsTruncatedAtTheRowCap() {
    runAsAdmin();
    List<OrganizationAuditEvent> rows = new ArrayList<>();
    for (int index = 0; index <= AdminConsoleService.MAX_EXPORT_ROWS; index++) {
      rows.add(event());
    }
    when(repository.exportWindowByScope(eq(AuditScope.PLATFORM), any(), any(), any()))
        .thenReturn(rows);

    AuditExport export = reader.export("TENANT_ADMIN", null, null);

    assertThat(export.truncated()).isTrue();
    String body = new String(export.body(), StandardCharsets.UTF_8);
    assertThat(body.lines().count()).isEqualTo(AdminConsoleService.MAX_EXPORT_ROWS + 1L);
  }

  @Test
  void anEmptyWindowExportsOnlyTheHeader() {
    runAsAdmin();
    when(repository.exportWindowByScope(eq(AuditScope.PLATFORM), any(), any(), any()))
        .thenReturn(List.of());

    AuditExport export = reader.export("TENANT_ADMIN", null, null);

    assertThat(new String(export.body(), StandardCharsets.UTF_8)).isEqualTo(AuditCsvWriter.HEADER);
    assertThat(export.truncated()).isFalse();
  }

  @Test
  void theProjectionCarriesEveryFieldIncludingTheScope() {
    OrganizationAuditEvent source = event();

    AdminAuditPageResponse.AuditEntry entry = PlatformAuditReader.entry(source);

    assertThat(entry.id()).isEqualTo(source.getId());
    assertThat(entry.entityType()).isEqualTo(source.getEntityType());
    assertThat(entry.entityId()).isEqualTo(source.getEntityId());
    assertThat(entry.action()).isEqualTo(source.getAction());
    assertThat(entry.oldValue()).isNull();
    assertThat(entry.newValue()).isEqualTo("reason=duplicate_slug");
    assertThat(entry.actorId()).isNull();
    assertThat(entry.createdAt()).isEqualTo(source.getCreatedAt());
    assertThat(entry.scope()).isEqualTo(AuditScope.TENANT);
  }

  @Test
  void theReaderAsksTheSessionForTheAdminRoleExactlyOnce() {
    runAsAdmin();
    when(repository.firstPageByScope(eq(AuditScope.PLATFORM), any())).thenReturn(List.of());

    reader.page("TENANT_ADMIN", null, 25);

    verify(adminScopeSession).asAdmin(any());
    ArgumentCaptor<Pageable> pageable = ArgumentCaptor.forClass(Pageable.class);
    verify(repository).firstPageByScope(eq(AuditScope.PLATFORM), pageable.capture());
    assertThat(pageable.getValue().getPageSize()).isEqualTo(26);
  }
}
