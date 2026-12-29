# End-to-end check of a running stack: browser entry point -> backend -> database and AI service.
$ErrorActionPreference = 'Stop'
$port = 5173
$envFile = Join-Path $PSScriptRoot '..\..\.env'
if (Test-Path $envFile) {
    $match = Select-String -Path $envFile -Pattern '^FRONTEND_PORT=(\d+)' | Select-Object -First 1
    if ($match) { $port = $match.Matches[0].Groups[1].Value }
}
$url = "http://127.0.0.1:$port/api/v1/system/status"
$deadline = (Get-Date).AddMinutes(3)

while ((Get-Date) -lt $deadline) {
    try {
        $result = Invoke-RestMethod -Uri $url -TimeoutSec 10
        if ($result.status -eq 'UP') { Write-Host "Smoke test passed. Open http://127.0.0.1:$port"; exit 0 }
        Write-Host "Waiting: status is $($result.status)"
    } catch {
        Write-Host 'Waiting for the application...'
    }
    Start-Sleep -Seconds 5
}
throw 'Smoke test failed: stack did not report UP. Run: docker compose logs'
