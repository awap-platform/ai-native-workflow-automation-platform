package com.awap.notification.domain;

import com.awap.common.api.AwapException;
import java.util.Locale;

/** Mobile platform allowed to register a push device token. */
public enum DevicePlatform {
  ANDROID,
  IOS,
  WEB;

  public static DevicePlatform parse(String raw) {
    if (raw == null || raw.isBlank()) {
      throw AwapException.validation("platform is required.");
    }
    try {
      return valueOf(raw.trim().toUpperCase(Locale.ROOT));
    } catch (IllegalArgumentException ex) {
      throw AwapException.validation("platform must be one of ANDROID, IOS or WEB.");
    }
  }
}
