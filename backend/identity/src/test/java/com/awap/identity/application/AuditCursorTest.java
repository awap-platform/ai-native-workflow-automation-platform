package com.awap.identity.application;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.awap.common.api.AwapException;
import java.time.Instant;
import java.util.Base64;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpStatus;

/** One cursor codec for both audit trails (issue #534). */
class AuditCursorTest {

  @Test
  void aCursorRoundTrips() {
    UUID id = UUID.randomUUID();
    Instant createdAt = Instant.parse("2026-12-11T08:30:15.123Z");

    AuditCursor decoded = AuditCursor.decode(AuditCursor.encode(createdAt, id));

    assertThat(decoded.createdAt()).isEqualTo(createdAt);
    assertThat(decoded.id()).isEqualTo(id);
  }

  @Test
  void aPositionSurvivesAnInstantWithNanos() {
    UUID id = UUID.randomUUID();
    Instant createdAt = Instant.parse("2026-01-01T00:00:00.000000001Z");

    assertThat(AuditCursor.decode(AuditCursor.encode(createdAt, id)).createdAt())
        .isEqualTo(createdAt);
  }

  @Test
  void garbageIsAValidationErrorNotACrash() {
    assertThatThrownBy(() -> AuditCursor.decode("not-a-cursor"))
        .isInstanceOf(AwapException.class)
        .satisfies(
            ex -> assertThat(((AwapException) ex).status()).isEqualTo(HttpStatus.BAD_REQUEST))
        .hasMessageContaining("cursor is invalid");
  }

  @Test
  void aPayloadWithoutTheSeparatorIsRejected() {
    String cursor = Base64.getUrlEncoder().withoutPadding().encodeToString("nopipe".getBytes());

    assertThatThrownBy(() -> AuditCursor.decode(cursor))
        .isInstanceOf(AwapException.class)
        .hasMessageContaining("cursor is invalid");
  }

  @Test
  void aPayloadWithATrailingSeparatorIsRejected() {
    String cursor =
        Base64.getUrlEncoder().withoutPadding().encodeToString("2026-01-01T00:00:00Z|".getBytes());

    assertThatThrownBy(() -> AuditCursor.decode(cursor))
        .isInstanceOf(AwapException.class)
        .hasMessageContaining("cursor is invalid");
  }

  @Test
  void aPayloadWithAnUnknownIdIsRejected() {
    String cursor =
        Base64.getUrlEncoder()
            .withoutPadding()
            .encodeToString("2026-01-01T00:00:00Z|not-a-uuid".getBytes());

    assertThatThrownBy(() -> AuditCursor.decode(cursor))
        .isInstanceOf(AwapException.class)
        .hasMessageContaining("cursor is invalid");
  }
}
