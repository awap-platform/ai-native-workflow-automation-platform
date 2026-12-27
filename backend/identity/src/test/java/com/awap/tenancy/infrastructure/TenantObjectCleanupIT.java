package com.awap.tenancy.infrastructure;

import static org.assertj.core.api.Assertions.assertThat;

import io.minio.BucketExistsArgs;
import io.minio.ListObjectsArgs;
import io.minio.MakeBucketArgs;
import io.minio.MinioClient;
import io.minio.PutObjectArgs;
import io.minio.SetBucketVersioningArgs;
import io.minio.messages.VersioningConfiguration;
import java.io.ByteArrayInputStream;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.UUID;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.testcontainers.DockerClientFactory;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.containers.wait.strategy.Wait;
import org.testcontainers.junit.jupiter.Testcontainers;

/**
 * Real MinIO proof for the tenant object purge (issue 652): every version under the tenant prefix
 * is removed from both tenant buckets while the objects of another tenant survive.
 */
@Testcontainers(disabledWithoutDocker = true)
class TenantObjectCleanupIT {

  private static final String MINIO_IMAGE = "quay.io/minio/minio:latest";

  static final GenericContainer<?> MINIO =
      new GenericContainer<>(MINIO_IMAGE)
          .withCommand("server /data")
          .withEnv("MINIO_ROOT_USER", "minioadmin")
          .withEnv("MINIO_ROOT_PASSWORD", "minioadmin")
          .withExposedPorts(9000)
          .waitingFor(
              Wait.forHttp("/minio/health/live")
                  .forPort(9000)
                  .withStartupTimeout(Duration.ofSeconds(90)));

  private static MinioClient client;
  private static MinioTenantObjectStore store;
  private static String promoted;
  private static String quarantine;

  @BeforeAll
  static void setUp() throws Exception {
    // The unit test covers the same code with a mocked client; run the real MinIO proof whenever
    // the image is available locally (the sandbox and CI runners cannot pull the MinIO registry).
    Assumptions.assumeTrue(
        imageAvailable(),
        "MinIO image not available locally; relying on MinioTenantObjectStoreTest");
    MINIO.start();
    client =
        MinioClient.builder()
            .endpoint("http://" + MINIO.getHost() + ":" + MINIO.getMappedPort(9000))
            .credentials("minioadmin", "minioadmin")
            .build();
    promoted = "awap-files-" + UUID.randomUUID();
    quarantine = "awap-quarantine-" + UUID.randomUUID();
    createVersionedBucket(promoted);
    createVersionedBucket(quarantine);
    store = new MinioTenantObjectStore(client, promoted, quarantine);
  }

  @AfterAll
  static void tearDown() {
    if (MINIO.isRunning()) {
      MINIO.stop();
    }
  }

  @Test
  void deletesEveryVersionOfTheTenantAndLeavesAnOtherTenantUntouched() throws Exception {
    UUID tenant = UUID.randomUUID();
    UUID other = UUID.randomUUID();
    put(promoted, tenant + "/file-1/report.txt", "first");
    put(promoted, tenant + "/file-1/report.txt", "second");
    put(quarantine, tenant + "/file-2/upload.txt", "pending");
    put(promoted, other + "/file-3/keep.txt", "keep");

    int deleted = store.deleteTenantObjects(tenant);

    assertThat(deleted).isEqualTo(3);
    assertThat(list(promoted, tenant + "/")).isEmpty();
    assertThat(list(quarantine, tenant + "/")).isEmpty();
    assertThat(list(promoted, other + "/")).containsExactly(other + "/file-3/keep.txt");
  }

  private static void put(String bucket, String name, String body) throws Exception {
    client.putObject(
        PutObjectArgs.builder().bucket(bucket).object(name).stream(
                new ByteArrayInputStream(body.getBytes(StandardCharsets.UTF_8)), body.length(), -1)
            .build());
  }

  private static java.util.List<String> list(String bucket, String prefix) throws Exception {
    java.util.List<String> names = new java.util.ArrayList<>();
    for (io.minio.Result<io.minio.messages.Item> result :
        client.listObjects(
            ListObjectsArgs.builder()
                .bucket(bucket)
                .prefix(prefix)
                .recursive(true)
                .includeVersions(true)
                .build())) {
      names.add(result.get().objectName());
    }
    return names;
  }

  private static void createVersionedBucket(String bucket) throws Exception {
    client.makeBucket(MakeBucketArgs.builder().bucket(bucket).build());
    client.setBucketVersioning(
        SetBucketVersioningArgs.builder()
            .bucket(bucket)
            .config(new VersioningConfiguration(VersioningConfiguration.Status.ENABLED, null))
            .build());
    assertThat(client.bucketExists(BucketExistsArgs.builder().bucket(bucket).build())).isTrue();
  }

  private static boolean imageAvailable() {
    try {
      DockerClientFactory.instance().client().inspectImageCmd(MINIO_IMAGE).exec();
      return true;
    } catch (RuntimeException ex) {
      return false;
    }
  }
}
