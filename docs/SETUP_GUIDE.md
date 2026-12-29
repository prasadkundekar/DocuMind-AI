# Setup guide (Windows 11)

## Run the stack
Needs Docker Desktop (WSL 2 backend) and VS Code.

```powershell
Set-ExecutionPolicy -Scope Process Bypass   # only for this window
Get-ChildItem -Recurse -Filter *.ps1 | Unblock-File
.\scripts\start.ps1
```
Open http://127.0.0.1:5173. Stop with `.\scripts\stop.ps1`.

## Develop one service on the host
Also install Python 3.12, Node 24 (22.22.2+ works; `jsdom@31` warns on older 22.x), JDK 21 and Maven 3.9+. Start the database first:
`docker compose up -d postgres; docker compose up flyway`. Read passwords from `.env`.

| Service | Commands (from its folder) |
|---|---|
| AI | `python -m venv .venv; .\.venv\Scripts\pip install -r requirements-dev.txt; $env:DB_PASSWORD='<DB_AI_PASSWORD>'; .\.venv\Scripts\uvicorn app.main:app --reload` |
| Backend | `$env:DB_PASSWORD='<DB_BACKEND_PASSWORD>'; mvn spring-boot:run` |
| Frontend | `npm ci; npm run dev` |

A host-run backend shows the AI service as available only if you also run the AI service on the host (port 8000).
Stop the matching containers first to free ports.

## Environment variables
| Variable | Used by | Default |
|---|---|---|
| POSTGRES_SUPERUSER_PASSWORD, DB_MIGRATOR_PASSWORD, DB_BACKEND_PASSWORD, DB_AI_PASSWORD | Compose | generated |
| JWT_SECRET | backend | generated (Base64 32-byte key, ≥256 bits required) |
| JWT_ISSUER, JWT_AUDIENCE, JWT_ACCESS_TTL | backend | documind-api, documind-web, 15m |
| REFRESH_TOKEN_TTL | backend | 7d |
| AUTH_COOKIE_SECURE | backend | true (Compose `.env.example` sets false for local HTTP) |
| AUTH_ALLOWED_ORIGINS | backend | http://127.0.0.1:5173,http://localhost:5173 |
| FRONTEND_PORT, BACKEND_PORT, POSTGRES_PORT | Compose | 5173, 8080, 5432 |
| LOG_LEVEL | backend, AI | INFO |
| DB_URL, DB_USER, DB_PASSWORD | backend | localhost URL, documind_backend, required |
| AI_SERVICE_URL, SERVER_PORT | backend | http://localhost:8000, 8080 |
| DB_HOST, DB_PORT, DB_NAME, DB_USER, DB_PASSWORD, DB_CONNECT_TIMEOUT | AI | localhost, 5432, documind, documind_ai, required, 3 |

## Troubleshooting
- **Port in use** (a local PostgreSQL often holds 5432): change the port in `.env`.
- **Password authentication failed** after recreating `.env`: roles are created only on an empty volume. `.\scripts\stop.ps1 -DeleteData` erases the database and fixes it.
- **init-roles.sh: bad interpreter**: the file has Windows line endings; convert it to LF, then delete the volume.
- **Anything else**: `docker compose ps -a` and `docker compose logs <service>`.
