# Builds and starts the whole stack, then runs the smoke test.
$ErrorActionPreference = 'Stop'
Set-Location (Join-Path $PSScriptRoot '..')

if (-not (Test-Path .env)) { & (Join-Path $PSScriptRoot 'setup.ps1') }
docker info *> $null
if ($LASTEXITCODE -ne 0) { throw 'Docker is not running. Start Docker Desktop and try again.' }

docker compose up --build -d
if ($LASTEXITCODE -ne 0) { throw 'docker compose failed. Run: docker compose logs' }
& (Join-Path $PSScriptRoot '..\tests\smoke\smoke.ps1')
