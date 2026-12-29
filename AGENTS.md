# Rules for coding agents
- Work on one roadmap phase at a time; ask before changing architecture or API contracts.
- Keep service boundaries in docs/SYSTEM_ARCHITECTURE.md. The AI service stays private.
- Never edit an applied Flyway migration; add a new one. Runtime roles never get DDL.
- No secrets in code or logs. No placeholder implementations.
- Never report a test as passing unless you ran it.
