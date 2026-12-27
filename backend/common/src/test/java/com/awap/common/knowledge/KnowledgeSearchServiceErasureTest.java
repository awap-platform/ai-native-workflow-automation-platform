package com.awap.common.knowledge;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import com.fasterxml.jackson.databind.ObjectMapper;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import java.io.IOException;
import java.util.UUID;
import org.junit.jupiter.api.Test;

/** Tenant-scoped knowledge index deletion used by subject erasure (issue 651). */
class KnowledgeSearchServiceErasureTest {

  private final UUID tenantId = UUID.randomUUID();
  private final UUID fileId = UUID.randomUUID();
  private final KnowledgeOpenSearchClient client = mock(KnowledgeOpenSearchClient.class);
  private final KnowledgeSearchService service =
      new KnowledgeSearchService(
          client,
          new KnowledgeChunkingService(),
          new ObjectMapper(),
          new SimpleMeterRegistry(),
          "awap-knowledge");

  @Test
  void deletesTheChunksOfOneFileForOneTenantAndReturnsTheDeletedCount() throws Exception {
    when(client.post(anyString(), anyString()))
        .thenReturn(new KnowledgeOpenSearchClient.Response(200, "{\"deleted\":4}"));

    assertThat(service.deleteDocument(tenantId, fileId)).isEqualTo(4);
  }

  @Test
  void aNonSuccessStatusCountsAFailureAndReturnsZero() throws Exception {
    when(client.post(anyString(), anyString()))
        .thenReturn(new KnowledgeOpenSearchClient.Response(503, "unavailable"));

    assertThat(service.deleteDocument(tenantId, fileId)).isZero();
  }

  @Test
  void anIndexFailureDegradesToZero() throws Exception {
    when(client.post(anyString(), anyString())).thenThrow(new IOException("down"));

    assertThat(service.deleteDocument(tenantId, fileId)).isZero();
  }

  @Test
  void anInterruptedDeletionRestoresTheInterruptFlag() throws Exception {
    when(client.post(anyString(), anyString())).thenThrow(new InterruptedException("stop"));
    try {
      assertThat(service.deleteDocument(tenantId, fileId)).isZero();
      assertThat(Thread.currentThread().isInterrupted()).isTrue();
    } finally {
      Thread.interrupted();
    }
  }
}
