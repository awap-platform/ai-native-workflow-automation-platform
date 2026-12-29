package com.awap.engine.application;

import java.util.function.Supplier;

/**
 * Runs one retention batch inside a transaction without leaking Spring proxies into the scheduler
 * unit tests (issue 653). The production implementation wraps a {@code TransactionTemplate}.
 */
@FunctionalInterface
public interface RetentionTransaction {

  <T> T execute(Supplier<T> work);
}
