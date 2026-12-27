# ISO 27001 control checklist

`iso27001-controls.yaml` is the single source of truth for the status of the AWAP Annex A controls.
It is validated by `scripts/check-iso-controls.mjs`, which runs in the `Docs Drift` job and also
proves that the family summary in [iso-27001-isms.md](../iso-27001-isms.md) still matches the file.

## What an entry carries

| Field | Meaning |
|---|---|
| `id` | Annex A control id, for example `A.5.1` or `A.8.15`. Unique. |
| `title` | The control title from ISO/IEC 27001:2022 Annex A. |
| `status` | One of `Implemented`, `Partial`, `Planned`, `Inherited`. |
| `implementation` | Repository-relative path to the artefact that implements the control, or `-`. |
| `evidence` | Repository-relative path to the test or script that proves it, or `-`. |
| `owner` | The role accountable for the control. Roles only, never a person. |
| `issue` | Tracking issue for an open gap (`#123`). Required for `Partial`, optional for `Planned`. |
| `inherited_from` | Required for `Inherited`; names the party that owns the control (cloud provider data centre). |

## Status rules

- **Implemented**: `implementation` and `evidence` are both real files, and `evidence` must be a
  test (`/test/`, `*Test.java`, `*IT.java`, `*.test.mjs`, or anything under `scripts/`). An
  Implemented row must not carry an issue.
- **Partial**: `implementation` exists and `issue` links an open tracking issue. An evidence path is
  optional but must resolve when present.
- **Planned**: no repository artefact yet; `implementation` and `evidence` are `-`. An issue is
  optional and must be open when present.
- **Inherited**: the control is owned by the cloud provider (see the ISMS scope statement);
  `inherited_from` is required.

Paths are repository-relative. An absolute path, a parent traversal or a URL is rejected so the
checklist can never cite customer or personal data outside the repository.

## Updating the checklist

1. Edit `iso27001-controls.yaml`: set the status, paths, owner and issue of each control you change.
2. Regenerate the summary block in `docs/iso-27001-isms.md`:

```sh
node scripts/check-iso-controls.mjs --render
```

3. Run the gate and its tests before pushing:

```sh
node scripts/check-iso-controls.mjs
node --test scripts/test/isoChecklist.test.mjs
```

The gate exits `0` when the checklist is valid and the summary matches, `1` on a control or parity
finding, and `2` when the checklist or the ISMS document cannot be read or is not valid YAML.

## Adding a new checklist field

The schema version is the `schema: 1` key. A field that is not listed in the table above fails the
gate with `unknown field` instead of being silently ignored, so bump the schema and extend
`scripts/lib/iso-controls.mjs` together with the tests when the shape changes.
