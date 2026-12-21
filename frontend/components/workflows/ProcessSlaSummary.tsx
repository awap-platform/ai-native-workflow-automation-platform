import {
  formatSlaDuration,
  formatWarningOffsets,
  parseProcessSla,
} from "../../lib/processSla";

/**
 * Read-only designer summary of the process SLA declared in the definition JSON (issue 624).
 * Shows the target and warning offsets, or a neutral state when the workflow has no SLA.
 */
export default function ProcessSlaSummary({ definitionJson }: { definitionJson: string }) {
  const policy = parseProcessSla(definitionJson);
  return (
    <section
      className="awap-designer__summary"
      aria-labelledby="process-sla-heading"
      data-testid="process-sla-summary"
    >
      <h2 id="process-sla-heading">Process SLA</h2>
      {policy ? (
        <>
          <p data-testid="process-sla-target">
            Target: {formatSlaDuration(policy.targetSeconds)} from start.
          </p>
          <p data-testid="process-sla-warnings">
            {formatWarningOffsets(policy.warningOffsetsSeconds)}
          </p>
        </>
      ) : (
        <p className="awap-designer__hint" data-testid="process-sla-empty">
          No process SLA configured.
        </p>
      )}
    </section>
  );
}
