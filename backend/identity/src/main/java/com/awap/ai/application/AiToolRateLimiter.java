package com.awap.ai.application;

import com.awap.common.api.AwapException;
import com.awap.common.api.ErrorCode;
import java.time.Instant;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Component;

/**
 * Per-tenant tool-call limit for the internal AI surface (issue #401). A compromised or looping AI
 * layer cannot mass-mutate one tenant faster than this budget.
 *
 * <p>The window is in-process. A multi-replica deployment should move it to Redis; the limitation
 * is documented in {@code docs/ai-and-script-security.md}.
 */
@Component
public class AiToolRateLimiter {

  private final int limitPerMinute;
  private final Map<UUID, Window> windows = new ConcurrentHashMap<>();

  @Autowired
  public AiToolRateLimiter(@Value("${awap.ai.tool.rate-limit-per-minute:600}") int limitPerMinute) {
    this.limitPerMinute = Math.max(1, limitPerMinute);
  }

  public void check(UUID tenantId) {
    long minute = Instant.now().getEpochSecond() / 60;
    Window window =
        windows.compute(
            tenantId,
            (key, current) ->
                current == null || current.minute() != minute
                    ? new Window(minute, 1)
                    : new Window(minute, current.count() + 1));
    if (window.count() > limitPerMinute) {
      throw new AwapException(
          ErrorCode.QUOTA_EXCEEDED,
          HttpStatus.TOO_MANY_REQUESTS,
          "The AI tool rate limit for this tenant was exceeded.");
    }
  }

  private record Window(long minute, int count) {}
}
