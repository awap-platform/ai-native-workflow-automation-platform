# Restore RTO drill evidence

- Result: **PASS**
- Measured RTO: 3s (threshold 14400s / 4 hour target)
- Fixture size: 306414 bytes; fixture row count: 80
- Projected production RTO: 2102532s
- Projection methodology: Linear fixture-size ratio to the documented production reference size with a 2x safety factor; see docs/dr-runbook.md RTO measurement.
- Commit: 5ea48c4ee0e5
- Run id: local-rto-20261223
- Generated: 2026-12-23T13:21:03.000Z

The timer starts before the throwaway restore target is prepared and stops after the restored
database passes readiness and Flyway validation. The fixture is a fixed test database, so the
production estimate is a linear byte-size projection with a safety factor and is not a claim
about production without the documented methodology. See docs/dr-runbook.md.
