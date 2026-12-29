# Creates .env with random database passwords and JWT signing key. Safe to re-run: an existing .env is kept.
$ErrorActionPreference = 'Stop'
Set-Location (Join-Path $PSScriptRoot '..')

if (Test-Path .env) { Write-Host '.env already exists; leaving it unchanged.'; return }

function New-Password {
    $bytes = New-Object byte[] 24
    $rng = [System.Security.Cryptography.RandomNumberGenerator]::Create()
    $rng.GetBytes($bytes)
    $rng.Dispose()
    -join ($bytes | ForEach-Object { $_.ToString('x2') })
}

function New-Base64Secret {
    $bytes = New-Object byte[] 32
    $rng = [System.Security.Cryptography.RandomNumberGenerator]::Create()
    $rng.GetBytes($bytes)
    $rng.Dispose()
    [Convert]::ToBase64String($bytes)
}

$lines = Get-Content .env.example | ForEach-Object {
    if ($_ -match '^(\w+_PASSWORD)=$') { "$($Matches[1])=$(New-Password)" }
    elseif ($_ -match '^JWT_SECRET=$') { "JWT_SECRET=$(New-Base64Secret)" }
    else { $_ }
}
Set-Content -Path .env -Value $lines -Encoding ascii
Write-Host 'Created .env with generated secrets.'
