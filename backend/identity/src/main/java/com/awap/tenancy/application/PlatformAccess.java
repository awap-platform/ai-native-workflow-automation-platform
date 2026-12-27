package com.awap.tenancy.application;

import com.awap.common.api.AwapException;
import com.awap.common.api.ErrorCode;
import org.springframework.http.HttpStatus;

/** Platform-level tenancy operations are reserved to a system administrator (issue 652). */
final class PlatformAccess {

  private PlatformAccess() {}

  static void requirePlatformAdmin(String role) {
    if (!"SYSTEM_ADMIN".equals(role)) {
      throw new AwapException(
          ErrorCode.FORBIDDEN,
          HttpStatus.FORBIDDEN,
          "Only a platform administrator can manage tenant deletion.");
    }
  }
}
