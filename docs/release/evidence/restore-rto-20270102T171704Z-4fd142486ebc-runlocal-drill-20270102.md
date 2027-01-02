# Restore RTO drill evidence

- Result: **PASS**
- Measured RTO: 27s (threshold 14400s / 4 hour target)
- Fixture size: 367450 bytes; fixture row count: 96
- Projected production RTO: 15779578s
- Projection methodology: Linear fixture-size ratio to the documented production reference size with a 2x safety factor; see docs/dr-runbook.md RTO measurement.
- Commit: 4fd142486ebc
- Run id: local-drill-20270102
- Generated: 2027-01-02T17:17:04.000Z

The timer starts before the throwaway restore target is prepared and stops after the restored
database passes readiness and Flyway validation. The fixture is a fixed test database, so the
production estimate is a linear byte-size projection with a safety factor and is not a claim
about production without the documented methodology. See docs/dr-runbook.md.
