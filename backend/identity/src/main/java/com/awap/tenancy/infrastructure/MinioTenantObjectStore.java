package com.awap.tenancy.infrastructure;

import com.awap.tenancy.application.TenantObjectStore;
import io.minio.ListObjectsArgs;
import io.minio.MinioClient;
import io.minio.RemoveObjectArgs;
import io.minio.Result;
import io.minio.messages.Item;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

/**
 * MinIO implementation of the tenant object purge (issue 652).
 *
 * <p>File object keys start with the tenant id ({@code <tenantId>/<fileId>/<name>}), so the purge
 * lists every version under that prefix in the promoted and the quarantine bucket and removes each
 * version by its version id; a plain delete would only add a delete marker and leave the old
 * versions readable. Incomplete multipart uploads are aborted by the bucket lifecycle rule that the
 * file module provisions. A listing or removal failure aborts the step so the worker records the
 * failure and can resume; it never reports a partial cleanup as done.
 */
@Component
public class MinioTenantObjectStore implements TenantObjectStore {

  private final MinioClient minioClient;
  private final List<String> buckets;

  public MinioTenantObjectStore(
      @Qualifier("minioClient") MinioClient minioClient,
      @Value("${awap.files.promoted-bucket:awap-files}") String promotedBucket,
      @Value("${awap.files.quarantine-bucket:awap-quarantine}") String quarantineBucket) {
    this.minioClient = minioClient;
    this.buckets = List.of(promotedBucket, quarantineBucket);
  }

  @Override
  public int deleteTenantObjects(UUID tenantId) {
    String prefix = tenantId + "/";
    int deleted = 0;
    for (String bucket : buckets) {
      for (Item item :
          collect(
              minioClient.listObjects(
                  ListObjectsArgs.builder()
                      .bucket(bucket)
                      .prefix(prefix)
                      .recursive(true)
                      .includeVersions(true)
                      .build()))) {
        deleteVersion(bucket, item);
        deleted++;
      }
    }
    return deleted;
  }

  private void deleteVersion(String bucket, Item item) {
    try {
      minioClient.removeObject(
          RemoveObjectArgs.builder()
              .bucket(bucket)
              .object(item.objectName())
              .versionId(item.versionId())
              .build());
    } catch (Exception ex) {
      throw new IllegalStateException("could not delete an object version of " + bucket, ex);
    }
  }

  private static List<Item> collect(Iterable<Result<Item>> results) {
    List<Item> items = new ArrayList<>();
    try {
      for (Result<Item> result : results) {
        items.add(result.get());
      }
    } catch (Exception ex) {
      throw new IllegalStateException("could not list the tenant objects", ex);
    }
    return items;
  }
}
