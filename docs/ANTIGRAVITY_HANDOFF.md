# Antigravity handoff

## Before importing
1. Unzip, run `.\scripts\start.ps1`, then `.\scripts\test.ps1`. Fix or note every failure: the Java code has never been compiled.
2. `git init; git add -A; git commit -m "Phase 1 foundation"` and push to GitHub so CI runs.

## Import
Open the `DocuMind-AI` folder as a workspace in Antigravity. Never paste `.env` contents into a prompt.

## First prompt
> Read AGENTS.md and every file in docs/. Run scripts/test.ps1 and report real results. Do not change code yet.
> List any mismatch between the documentation and the code.

## Each phase (2 to 9), one at a time on its own branch
> Read AGENTS.md, then Phase N in docs/DEVELOPMENT_ROADMAP.md with the API, database and security documents.
> Propose a plan listing files to change and wait for my approval.

After approval:
> Implement the approved plan. Add the listed tests, run them, show the output, and update the documentation.
> Do not start the next phase.

Before merging: run the tests yourself, check every acceptance criterion, read the diff and make sure you can explain
it in an interview.
