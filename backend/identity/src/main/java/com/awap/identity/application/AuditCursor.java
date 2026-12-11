package com.awap.identity.application;

import com.awap.common.api.AwapException;
import com.awap.common.api.ErrorCode;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.Base64;
import java.util.UUID;
import org.springframework.http.HttpStatus;

/**
 * The keyset cursor of an audit page: the {@code (createdAt, id)} of the last row already returned.
 *
 * <p>One codec serves both trails (issue #534) so the tenant page and the platform page cannot
 * drift apart, and a cursor minted for one scope is just a position — the scope is supplied by the
 * reader and never read from the cursor, which is why a replayed cursor cannot cross scopes.
 */
public record AuditCursor(Instant createdAt, UUID id) {

  /** Opaque cursor for the last row of a page. */
  public static String encode(Instant createdAt, UUID id) {
    String raw = createdAt.toString() + "|" + id;
    return Base64.getUrlEncoder()
        .withoutPadding()
        .encodeToString(raw.getBytes(StandardCharsets.UTF_8));
  }

  /** Parses a cursor minted by {@link #encode}, rejecting anything else as a bad request. */
  public static AuditCursor decode(String cursor) {
    try {
      String raw = new String(Base64.getUrlDecoder().decode(cursor), StandardCharsets.UTF_8);
      int separator = raw.lastIndexOf('|');
      if (separator <= 0 || separator == raw.length() - 1) {
        throw new IllegalArgumentException("missing separator");
      }
      return new AuditCursor(
          Instant.parse(raw.substring(0, separator)),
          UUID.fromString(raw.substring(separator + 1)));
    } catch (RuntimeException ex) {
      throw new AwapException(
          ErrorCode.VALIDATION_FAILED, HttpStatus.BAD_REQUEST, "cursor is invalid.");
    }
  }
}
