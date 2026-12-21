package com.awap.workflow.interfaces.dto;

import com.awap.workflow.domain.ProcessSlaPolicy;
import java.util.List;

/** Public representation of a process-level SLA policy (issue 624). */
public record ProcessSlaDto(long targetSeconds, List<Long> warningOffsetsSeconds) {

  public ProcessSlaDto {
    warningOffsetsSeconds =
        warningOffsetsSeconds == null ? List.of() : List.copyOf(warningOffsetsSeconds);
  }

  public static ProcessSlaDto from(ProcessSlaPolicy policy) {
    return policy == null
        ? null
        : new ProcessSlaDto(policy.targetSeconds(), policy.warningOffsetsSeconds());
  }
}
