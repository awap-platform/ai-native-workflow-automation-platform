package com.awap.incident.domain;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.awap.common.api.AwapException;
import java.util.List;
import java.util.Set;
import org.junit.jupiter.api.Test;

/** Classification mapping, highest-impact default and validated override rules (issue 630). */
class IncidentClassificationTest {

  @Test
  void mapsTenantWideOutageDataLossAndSecurityEventToSev1() {
    for (IncidentImpact impact :
        List.of(
            IncidentImpact.TENANT_WIDE_OUTAGE,
            IncidentImpact.DATA_LOSS,
            IncidentImpact.SECURITY_EVENT)) {
      IncidentClassification.Result result =
          IncidentClassification.classify(Set.of(impact), null, null);
      assertThat(result.severity()).isEqualTo(IncidentSeverity.SEV1);
      assertThat(result.defaultSeverity()).isEqualTo(IncidentSeverity.SEV1);
      assertThat(result.overrideApplied()).isFalse();
      assertThat(result.justification()).isNull();
    }
  }

  @Test
  void mapsDegradedCoreWorkflowToSev2AndSingleTenantInconvenienceToSev3() {
    assertThat(
            IncidentClassification.classify(
                    Set.of(IncidentImpact.DEGRADED_CORE_WORKFLOW), null, null)
                .severity())
        .isEqualTo(IncidentSeverity.SEV2);
    assertThat(
            IncidentClassification.classify(
                    Set.of(IncidentImpact.SINGLE_TENANT_INCONVENIENCE), null, null)
                .severity())
        .isEqualTo(IncidentSeverity.SEV3);
  }

  @Test
  void defaultsToTheHighestMatchingSeverity() {
    IncidentClassification.Result lowestFirst =
        IncidentClassification.classify(
            List.of(
                IncidentImpact.SINGLE_TENANT_INCONVENIENCE, IncidentImpact.DEGRADED_CORE_WORKFLOW),
            null,
            null);
    assertThat(lowestFirst.severity()).isEqualTo(IncidentSeverity.SEV2);

    IncidentClassification.Result highestFirst =
        IncidentClassification.classify(
            List.of(
                IncidentImpact.DEGRADED_CORE_WORKFLOW, IncidentImpact.SINGLE_TENANT_INCONVENIENCE),
            null,
            null);
    assertThat(highestFirst.severity()).isEqualTo(IncidentSeverity.SEV2);
  }

  @Test
  void rejectsAnEmptyImpactWithAValidationError() {
    assertThatThrownBy(
            () -> IncidentClassification.classify(java.util.Collections.emptyList(), null, null))
        .isInstanceOf(AwapException.class)
        .hasMessageContaining("impact");
    assertThatThrownBy(() -> IncidentClassification.classify(null, null, null))
        .isInstanceOf(AwapException.class);
    assertThatThrownBy(
            () ->
                IncidentClassification.classify(
                    java.util.Arrays.asList((IncidentImpact) null), null, null))
        .isInstanceOf(AwapException.class)
        .hasMessageContaining("null");
  }

  @Test
  void requiresAJustificationToDowngradeASev1Impact() {
    assertThatThrownBy(
            () ->
                IncidentClassification.classify(
                    Set.of(IncidentImpact.TENANT_WIDE_OUTAGE), IncidentSeverity.SEV2, "   "))
        .isInstanceOf(AwapException.class)
        .hasMessageContaining("justification");

    IncidentClassification.Result result =
        IncidentClassification.classify(
            Set.of(IncidentImpact.TENANT_WIDE_OUTAGE),
            IncidentSeverity.SEV2,
            "  limited to one region  ");
    assertThat(result.severity()).isEqualTo(IncidentSeverity.SEV2);
    assertThat(result.defaultSeverity()).isEqualTo(IncidentSeverity.SEV1);
    assertThat(result.overrideApplied()).isTrue();
    assertThat(result.justification()).isEqualTo("limited to one region");
  }

  @Test
  void allowsASameSeverityOrUpgradeOverride() {
    IncidentClassification.Result same =
        IncidentClassification.classify(
            Set.of(IncidentImpact.DATA_LOSS), IncidentSeverity.SEV1, null);
    assertThat(same.severity()).isEqualTo(IncidentSeverity.SEV1);
    assertThat(same.overrideApplied()).isFalse();
    assertThat(same.justification()).isNull();

    IncidentClassification.Result upgrade =
        IncidentClassification.classify(
            Set.of(IncidentImpact.SINGLE_TENANT_INCONVENIENCE), IncidentSeverity.SEV1, " ");
    assertThat(upgrade.severity()).isEqualTo(IncidentSeverity.SEV1);
    assertThat(upgrade.overrideApplied()).isTrue();
    assertThat(upgrade.justification()).isNull();
  }
}
