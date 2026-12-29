package com.awap.engine.application;

import java.util.function.Supplier;
import org.springframework.stereotype.Component;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

/** Production transaction boundary for a single execution-log retention batch (issue 653). */
@Component
public class SpringRetentionTransaction implements RetentionTransaction {

  private final TransactionTemplate transactionTemplate;

  public SpringRetentionTransaction(PlatformTransactionManager transactionManager) {
    this.transactionTemplate = new TransactionTemplate(transactionManager);
  }

  @Override
  public <T> T execute(Supplier<T> work) {
    return transactionTemplate.execute(status -> work.get());
  }
}
