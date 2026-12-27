package com.awap.tenancy.infrastructure;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import io.minio.ListObjectsArgs;
import io.minio.MinioClient;
import io.minio.RemoveObjectArgs;
import io.minio.Result;
import io.minio.messages.Item;
import java.util.List;
import java.util.UUID;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

class MinioTenantObjectStoreTest {

  private static final UUID TENANT = UUID.randomUUID();

  private final MinioClient minioClient = mock(MinioClient.class);
  private final MinioTenantObjectStore store =
      new MinioTenantObjectStore(minioClient, "awap-files", "awap-quarantine");

  @BeforeEach
  void setUp() throws Exception {
    when(minioClient.listObjects(any(ListObjectsArgs.class))).thenReturn(List.of());
  }

  @Test
  void deletesEveryVersionInBothTenantBucketsUnderTheTenantPrefix() throws Exception {
    Item promotedV1 = item(TENANT + "/file-1/report.pdf", "v1");
    Item promotedV2 = item(TENANT + "/file-1/report.pdf", "v2");
    Item quarantine = item(TENANT + "/file-2/upload.bin", "v3");
    when(minioClient.listObjects(any(ListObjectsArgs.class)))
        .thenReturn(List.of(new Result<>(promotedV1), new Result<>(promotedV2)))
        .thenReturn(List.of(new Result<>(quarantine)));

    int deleted = store.deleteTenantObjects(TENANT);

    assertThat(deleted).isEqualTo(3);
    ArgumentCaptor<ListObjectsArgs> listings = ArgumentCaptor.forClass(ListObjectsArgs.class);
    verify(minioClient, org.mockito.Mockito.times(2)).listObjects(listings.capture());
    assertThat(listings.getAllValues())
        .allSatisfy(
            args -> {
              assertThat(args.bucket()).isIn("awap-files", "awap-quarantine");
              assertThat(args.prefix()).isEqualTo(TENANT + "/");
              assertThat(args.recursive()).isTrue();
              assertThat(args.includeVersions()).isTrue();
            });
    ArgumentCaptor<RemoveObjectArgs> removals = ArgumentCaptor.forClass(RemoveObjectArgs.class);
    verify(minioClient, org.mockito.Mockito.times(3)).removeObject(removals.capture());
    assertThat(removals.getAllValues())
        .extracting(RemoveObjectArgs::versionId)
        .containsExactly("v1", "v2", "v3");
    assertThat(removals.getAllValues().get(2).bucket()).isEqualTo("awap-quarantine");
  }

  @Test
  void returnsZeroWhenTheTenantHasNoObjects() {
    assertThat(store.deleteTenantObjects(TENANT)).isZero();
  }

  @Test
  void aListingErrorAbortsTheStepInsteadOfReportingASuccessfulCleanup() throws Exception {
    when(minioClient.listObjects(any(ListObjectsArgs.class)))
        .thenReturn(List.of(new Result<>(new java.io.IOException("minio is down"))));

    assertThatThrownBy(() -> store.deleteTenantObjects(TENANT))
        .isInstanceOf(IllegalStateException.class)
        .hasMessageContaining("list the tenant objects");
  }

  @Test
  void aRemovalErrorNamesTheBucketAndAborts() throws Exception {
    Item item = item(TENANT + "/file-1/a.txt", "v1");
    when(minioClient.listObjects(any(ListObjectsArgs.class)))
        .thenReturn(List.of(new Result<>(item)));
    doThrow(new IllegalStateException("access denied"))
        .when(minioClient)
        .removeObject(any(RemoveObjectArgs.class));

    assertThatThrownBy(() -> store.deleteTenantObjects(TENANT))
        .isInstanceOf(IllegalStateException.class)
        .hasMessageContaining("could not delete an object version of awap-files");
  }

  private static Item item(String name, String versionId) {
    Item item = mock(Item.class);
    when(item.objectName()).thenReturn(name);
    when(item.versionId()).thenReturn(versionId);
    return item;
  }
}
