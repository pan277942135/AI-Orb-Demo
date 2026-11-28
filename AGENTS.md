# Repository Instructions — AI-Orb-Demo

## Mandatory development mode: Main-only

- The only active development branch is `main`. Treat it as the sole source of truth.
- Before any work, fetch and record the latest remote Main SHA.
- Make all code, asset, test, and documentation changes directly on Main.
- Do not create, switch to, or work from feature, fix, release, task, or other development branches.
- Do not create Pull Requests for routine development. Do not leave completed work waiting on a separate branch.
- Never force-push, rewrite history, or overwrite a newer Main commit.
- For legacy branches, inspect their unique commits and file diffs against the latest Main; selectively port only verified, still-relevant changes directly into Main. Never merge stale or experimental branch tips wholesale.
- Run relevant tests and build checks. Tie CI, APKs, evidence, logs, and SHA-256 values to one exact Main commit.
- Re-read remote Main after pushing and verify the final SHA.
- If direct Main writes are blocked by permissions or repository rules, report `MAIN_PUSH_BLOCKED`; do not create a branch or PR as a workaround.
- Never report GPU/device visual acceptance as PASS without actual device/GPU evidence.

Read and follow `docs/DEVELOPMENT_MAIN_ONLY_POLICY_V1.md` before every Work.

This file supersedes older repository instructions that require creating implementation branches or Pull Requests. Preserve historical contract baselines as provenance, but always re-audit them against the current Main HEAD.
