package com.awap.notification.application;

import com.awap.notification.domain.NotificationChannel;
import java.util.UUID;

/** Hook invoked when a PUSH delivery fails permanently so the device token can be revoked. */
public interface PushTokenRevoker {

  void revokeIfPush(UUID tenantId, NotificationChannel channel, String recipient, String reason);
}
