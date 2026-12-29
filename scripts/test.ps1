# Runs every test suite. Needs Python 3.12, Node 22.12+, JDK 21, Maven 3.9+ and Docker Desktop.
$ErrorActionPreference = 'Stop'
$root = Join-Path $PSScriptRoot '..'

function Invoke-Step($command) {
    Write-Host "> $command"
    Invoke-Expression $command
    if ($LASTEXITCODE -ne 0) { throw "Failed: $command" }
}

Set-Location (Join-Path $root 'ai-service')
if (-not (Test-Path .venv)) { Invoke-Step 'python -m venv .venv' }
Invoke-Step '.\.venv\Scripts\python -m pip install -q -r requirements-dev.txt'
Invoke-Step '.\.venv\Scripts\python -m pytest -q'

Set-Location (Join-Path $root 'frontend')
Invoke-Step 'npm ci'
Invoke-Step 'npm test'
Invoke-Step 'npm run build'

Set-Location (Join-Path $root 'backend')
Invoke-Step 'mvn -B verify'
Set-Location $root
