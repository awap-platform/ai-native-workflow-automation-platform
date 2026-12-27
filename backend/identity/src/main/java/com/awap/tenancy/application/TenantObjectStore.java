package com.awap.tenancy.application;

import java.util.UUID;

/** Removes every object version a tenant owns from the object store (issue 652). */
public interface TenantObjectStore {

  /**
   * Deletes every version of every object under the tenant prefix in the tenant buckets and returns
   * how many were removed.
   */
  int deleteTenantObjects(UUID tenantId);
}
