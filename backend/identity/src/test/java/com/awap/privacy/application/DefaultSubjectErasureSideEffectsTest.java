package com.awap.privacy.application;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import com.awap.common.knowledge.KnowledgeSearchService;
import com.awap.notification.application.NotificationPreferenceService;
import com.awap.privacy.infrastructure.SubjectErasureRepository;
import java.util.List;
import java.util.UUID;
import org.junit.jupiter.api.Test;

class DefaultSubjectErasureSideEffectsTest {

  private static final UUID TENANT = UUID.randomUUID();
  private static final UUID SUBJECT = UUID.randomUUID();

  private final NotificationPreferenceService preferenceService =
      mock(NotificationPreferenceService.class);
  private final SubjectErasureRepository erasureRepository = mock(SubjectErasureRepository.class);
  private final KnowledgeSearchService knowledgeSearchService = mock(KnowledgeSearchService.class);
  private final DefaultSubjectErasureSideEffects sideEffects =
      new DefaultSubjectErasureSideEffects(
          preferenceService, erasureRepository, knowledgeSearchService);

  @Test
  void evictsTheTenantPreferenceCacheAndReportsWhetherAnEntryExisted() {
    when(preferenceService.evictTenant(TENANT)).thenReturn(true);
    assertThat(sideEffects.evictCaches(TENANT, SUBJECT)).isEqualTo(1);

    when(preferenceService.evictTenant(TENANT)).thenReturn(false);
    assertThat(sideEffects.evictCaches(TENANT, SUBJECT)).isZero();
  }

  @Test
  void deletesEveryIndexedFileOfTheSubjectAndSumsTheDeletedChunks() {
    UUID first = UUID.randomUUID();
    UUID second = UUID.randomUUID();
    when(erasureRepository.findOwnedFileIds(TENANT, SUBJECT)).thenReturn(List.of(first, second));
    when(knowledgeSearchService.deleteDocument(TENANT, first)).thenReturn(2);
    when(knowledgeSearchService.deleteDocument(TENANT, second)).thenReturn(3);

    assertThat(sideEffects.deleteIndexEntries(TENANT, SUBJECT)).isEqualTo(5);

    when(erasureRepository.findOwnedFileIds(TENANT, SUBJECT)).thenReturn(List.of());
    assertThat(sideEffects.deleteIndexEntries(TENANT, SUBJECT)).isZero();
  }
}
