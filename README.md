# DocuMind AI

Your documents. Your knowledge. One intelligent workspace.

A document question-answering platform with cited answers. **Current state: Phase 2 (authentication & user management implemented; live Docker/PostgreSQL integration deferred).**
No uploads, embeddings or RAG yet.

## Quick start (Windows 11, Docker Desktop)
```powershell
Set-ExecutionPolicy -Scope Process Bypass
Get-ChildItem -Recurse -Filter *.ps1 | Unblock-File
.\scripts\start.ps1
```
Open http://127.0.0.1:5173. Details: [setup guide](docs/SETUP_GUIDE.md), [architecture](docs/SYSTEM_ARCHITECTURE.md),
[roadmap](docs/DEVELOPMENT_ROADMAP.md), [handoff](docs/ANTIGRAVITY_HANDOFF.md), [verification](docs/VERIFICATION.md).
