param(
    [ValidateRange(1, 65535)][int]$FrontendPort = 8443,
    [ValidateRange(1, 65535)][int]$ApiPort = 8080
)

$ErrorActionPreference = "Stop"
$repoRoot = (Resolve-Path (Join-Path $PSScriptRoot "..")).Path
$frontendRoot = Join-Path $repoRoot "frontend"
$pnpmCommand = Get-Command pnpm.cmd,pnpm -ErrorAction SilentlyContinue | Select-Object -First 1
if (-not $pnpmCommand) { throw "pnpm was not found on PATH." }

$env:API_PROXY_TARGET = "http://127.0.0.1:$ApiPort"
$env:PORT = [string]$FrontendPort
Set-Location -LiteralPath $frontendRoot
Write-Host "Starting Vite on 0.0.0.0:$FrontendPort with REST/SSE proxy to $env:API_PROXY_TARGET."
& $pnpmCommand.Source exec vite --host 0.0.0.0 --port $FrontendPort --strictPort
$exitCode = $LASTEXITCODE
if ($exitCode -ne 0) {
    Write-Host "Frontend exited with code $exitCode. Review the error above."
}
exit $exitCode
