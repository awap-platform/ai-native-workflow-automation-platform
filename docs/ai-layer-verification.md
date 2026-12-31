# AI layer verification record

This record captures a reproducible local run of every AI layer check on current `main` (issue
#739). Re-run it after prompt, proto, dependency or evaluation changes.

## Environment and commit

- Date: 2026-12-31
- Commit: `f2958ceb5f4b73e3d5b0962448af8f63f52de83c` (`main`)
- Python: 3.15.3, uv 0.13.13, 57 locked packages

## Commands and results

| Command | Result |
|---|---|
| `cd ai-layer && uv sync --locked` | 57 packages resolved, 54 checked, locked sync clean |
| `cd ai-layer && uv run ruff check .` | `All checks passed!` |
| `cd ai-layer && uv run ruff format --check .` | 114 files already formatted |
| `cd ai-layer && uv run pytest` | 401 passed, 1 skipped |
| `node --test scripts/test/check-python-deps.test.mjs` | 5 pass, 0 fail |
| `node scripts/check-python-deps.mjs` | all 8 AI-layer runtime dependencies are used or allowlisted |
| `node --test scripts/test/check-prompt-versions.test.mjs` | 18 pass, 0 fail |
| `node scripts/check-prompt-versions.mjs` | 7 registered immutable prompts, review records present |
| `node --test scripts/test/check-proto-compatibility.test.mjs` | 7 pass, 0 fail |
| `node scripts/check-proto-compatibility.mjs` | backward compatible with the recorded baseline |
| `node --test scripts/test/knowledge-reindex.test.mjs` | 18 pass, 0 fail |
| Protobuf stub regeneration (`grpc_tools.protoc` for `ai/v1/copilot.proto`) then `git diff --exit-code ai/v1` | no diff |
| `cd ai-layer && uv run python compat_check.py` | `Python 3.15.3` C-based dependencies OK |
| `cd ai-layer && uv run python -m eval.evaluate --mode deterministic --gate --baseline eval/baseline.v1.json ...` | `All gates passed.` |
| `cd ai-layer && uv run python -m eval.prompt_locale_eval --golden-set eval/golden_set.tr.v1.jsonl --locale tr --gate ...` | `All prompt-locale gates passed.` |
| `cd ai-layer && uv run python -m eval.retrieval --fixture eval/knowledge_retrieval.v1.json --gate` | `Retrieval gate passed.` |
| `cd ai-layer && uv run python -m eval.retrieval_metrics --fixture eval/knowledge_retrieval_graded.v1.json --k 2 --gate` | `Retrieval gate passed.` |
| `cd ai-layer && uv run python -m eval.retrieval_metrics --fixture eval/knowledge_retrieval_semantic.v1.json --k 2 --gate` | `Retrieval gate passed.` |

The single skipped pytest case is `tests/test_copilot_stream.py:109`: the suite-wide AI
budget/rate guard rejected that test tenant in this local run; it is a conditional skip and is not
a failure.

## Coverage measurement

`cd ai-layer && uv run --with pytest-cov pytest --cov=app --cov-branch --cov-report=term` reported
91% total line coverage and 87% branch coverage over `ai-layer/app` (3025 statements, 223 missed;
724 branches, 94 partial). This verification issue changes no Python files, so the changed-line
threshold (100% line and branch coverage for changed Python helpers) is vacuously satisfied and no
`pytest-cov` or coverage configuration change was required. The ephemeral `.coverage` file and
temporary evaluation outputs were deleted; `git status --porcelain` is empty.
