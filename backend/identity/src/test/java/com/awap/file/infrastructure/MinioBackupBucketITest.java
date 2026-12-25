package com.awap.file.infrastructure;

import static org.assertj.core.api.Assertions.assertThat;

import io.minio.GetBucketVersioningArgs;
import io.minio.GetObjectArgs;
import io.minio.GetObjectLockConfigurationArgs;
import io.minio.ListObjectsArgs;
import io.minio.MakeBucketArgs;
import io.minio.MinioClient;
import io.minio.PutObjectArgs;
import io.minio.SetBucketVersioningArgs;
import io.minio.SetObjectLockConfigurationArgs;
import io.minio.messages.Item;
import io.minio.messages.ObjectLockConfiguration;
import io.minio.messages.RetentionDurationDays;
import io.minio.messages.RetentionMode;
import io.minio.messages.VersioningConfiguration;
import java.io.ByteArrayInputStream;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.testcontainers.DockerClientFactory;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.containers.wait.strategy.Wait;
import org.testcontainers.junit.jupiter.Testcontainers;

/** Real MinIO proof that the backup bucket keeps versioning, object lock and prior versions. */
@Testcontainers(disabledWithoutDocker = true)
class MinioBackupBucketITest {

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

  @BeforeAll
  static void setUp() {
    Assumptions.assumeTrue(
        imageAvailable(), "MinIO image not available locally; relying on the manifest tests");
    MINIO.start();
    client =
        MinioClient.builder()
            .endpoint("http://" + MINIO.getHost() + ":" + MINIO.getMappedPort(9000))
            .credentials("minioadmin", "minioadmin")
            .build();
  }

  @AfterAll
  static void tearDown() {
    if (MINIO.isRunning()) {
      MINIO.stop();
    }
  }

  private static boolean imageAvailable() {
    try {
      DockerClientFactory.instance().client().inspectImageCmd(MINIO_IMAGE).exec();
      return true;
    } catch (RuntimeException ex) {
      return false;
    }
  }

  private static void put(MinioClient minio, String bucket, String key, String body)
      throws Exception {
    byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
    minio.putObject(
        PutObjectArgs.builder().bucket(bucket).object(key).stream(
                new ByteArrayInputStream(bytes), bytes.length, -1)
            .build());
  }

  @Test
  void bucketIsVersionedGovernanceLockedForNinetyDaysAndKeepsPriorVersions() throws Exception {
    String bucket = "awap-postgres-backups-" + UUID.randomUUID();
    client.makeBucket(MakeBucketArgs.builder().bucket(bucket).objectLock(true).build());
    client.setBucketVersioning(
        SetBucketVersioningArgs.builder()
            .bucket(bucket)
            .config(new VersioningConfiguration(VersioningConfiguration.Status.ENABLED, null))
            .build());
    client.setObjectLockConfiguration(
        SetObjectLockConfigurationArgs.builder()
            .bucket(bucket)
            .config(
                new ObjectLockConfiguration(
                    RetentionMode.GOVERNANCE, new RetentionDurationDays(90)))
            .build());

    assertThat(
            client
                .getBucketVersioning(GetBucketVersioningArgs.builder().bucket(bucket).build())
                .status())
        .isEqualTo(VersioningConfiguration.Status.ENABLED);
    ObjectLockConfiguration lock =
        client.getObjectLockConfiguration(
            GetObjectLockConfigurationArgs.builder().bucket(bucket).build());
    assertThat(lock.mode()).isEqualTo(RetentionMode.GOVERNANCE);
    assertThat(((RetentionDurationDays) lock.duration()).duration()).isEqualTo(90);

    String key = "awap-20261225T000000Z.dump.gz.gpg";
    put(client, bucket, key, "first-version");
    put(client, bucket, key, "second-version");

    List<String> versions = new ArrayList<>();
    for (var result :
        client.listObjects(
            ListObjectsArgs.builder()
                .bucket(bucket)
                .prefix(key)
                .recursive(true)
                .includeVersions(true)
                .build())) {
      Item item = result.get();
      if (item.objectName().equals(key) && !item.isDeleteMarker()) {
        versions.add(item.versionId());
      }
    }
    assertThat(versions).hasSize(2);

    List<String> bodies = new ArrayList<>();
    for (String versionId : versions) {
      try (var response =
          client.getObject(
              GetObjectArgs.builder().bucket(bucket).object(key).versionId(versionId).build())) {
        bodies.add(new String(response.readAllBytes(), StandardCharsets.UTF_8));
      }
    }
    assertThat(bodies).containsExactlyInAnyOrder("first-version", "second-version");
  }
}
