package com.awap.privacy.application;

import com.awap.common.knowledge.KnowledgeSearchService;
import com.awap.notification.application.NotificationPreferenceService;
import com.awap.privacy.infrastructure.SubjectErasureRepository;
import java.util.UUID;
import org.springframework.stereotype.Component;

/**
 * Default subject erasure side effects (issue 651).
 *
 * <p>The notification preference cache is tenant-scoped, so the tenant entry is evicted. The
 * knowledge search index holds one document per chunk of a file; every file the subject created is
 * deleted through the tenant-scoped delete-by-query of the search service.
 */
@Component
public class DefaultSubjectErasureSideEffects implements SubjectErasureSideEffects {

  private final NotificationPreferenceService preferenceService;
  private final SubjectErasureRepository erasureRepository;
  private final KnowledgeSearchService knowledgeSearchService;

  public DefaultSubjectErasureSideEffects(
      NotificationPreferenceService preferenceService,
      SubjectErasureRepository erasureRepository,
      KnowledgeSearchService knowledgeSearchService) {
    this.preferenceService = preferenceService;
    this.erasureRepository = erasureRepository;
    this.knowledgeSearchService = knowledgeSearchService;
  }

  @Override
  public int evictCaches(UUID tenantId, UUID subjectId) {
    return preferenceService.evictTenant(tenantId) ? 1 : 0;
  }

  @Override
  public int deleteIndexEntries(UUID tenantId, UUID subjectId) {
    int deleted = 0;
    for (UUID fileId : erasureRepository.findOwnedFileIds(tenantId, subjectId)) {
      deleted += knowledgeSearchService.deleteDocument(tenantId, fileId);
    }
    return deleted;
  }
}
