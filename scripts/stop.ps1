# Stops the stack. -DeleteData also removes the database volume (irreversible).
param([switch]$DeleteData)
Set-Location (Join-Path $PSScriptRoot '..')
if ($DeleteData) { docker compose down --volumes } else { docker compose down }
