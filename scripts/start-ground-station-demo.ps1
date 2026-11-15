param(
    [switch]$NoBrowser,
    [switch]$SkipBuild
)

$ErrorActionPreference = "Stop"
$launcher = Join-Path $PSScriptRoot "start-ground-station.ps1"
$arguments = @()
if ($NoBrowser) { $arguments += "-NoBrowser" }
if ($SkipBuild) { $arguments += "-SkipBuild" }
& $launcher @arguments
exit $LASTEXITCODE
