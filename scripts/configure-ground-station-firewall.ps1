#requires -RunAsAdministrator
param(
    [ValidateRange(1, 65535)][int]$FrontendPort = 8443
)

$ErrorActionPreference = "Stop"
$ownedRuleNames = @(
    "Satellite Telemetry Monitor - Frontend",
    "Satellite Telemetry Monitor - Satellite TCP",
    "Satellite Telemetry Monitor - Telemetry UDP"
)
foreach ($ruleName in $ownedRuleNames) {
    Get-NetFirewallRule -DisplayName $ruleName -ErrorAction SilentlyContinue | Remove-NetFirewallRule
}

New-NetFirewallRule -DisplayName "Satellite Telemetry Monitor - Frontend" `
    -Description "Satellite Telemetry Monitor browser dashboard; Private profile and local subnet only." `
    -Direction Inbound -Action Allow -Enabled True -Profile Private -Protocol TCP `
    -LocalPort $FrontendPort -RemoteAddress LocalSubnet | Out-Null

Write-Host "Created the browser-only inbound rule for TCP $FrontendPort on the Private profile and LocalSubnet."
Write-Host "TCP 6000 and UDP 5001 are not opened for remote browser laptops. No Public-profile rules were created. Run this script from an elevated PowerShell window."
