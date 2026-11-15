param(
    [Parameter(Mandatory = $true)][ValidateSet("SAT-01", "SAT-02", "SAT-03")][string]$SatelliteId,
    [Parameter(Mandatory = $true)][string]$GroundStationIp,
    [ValidateRange(1, 65535)][int]$TcpPort = 6000,
    [ValidateRange(1, 65535)][int]$UdpPort = 5001,
    [ValidateRange(1, 65535)][int]$ApiPort = 8080
)

$ErrorActionPreference = "Stop"

function Invoke-CapturedCommand([string]$CommandPath, [string]$Arguments) {
    $startInfo = New-Object System.Diagnostics.ProcessStartInfo
    $startInfo.FileName = $CommandPath
    $startInfo.Arguments = $Arguments
    $startInfo.UseShellExecute = $false
    $startInfo.RedirectStandardOutput = $true
    $startInfo.RedirectStandardError = $true
    $process = New-Object System.Diagnostics.Process
    $process.StartInfo = $startInfo
    if (-not $process.Start()) { throw "Could not start $CommandPath." }
    $standardOutputTask = $process.StandardOutput.ReadToEndAsync()
    $standardErrorTask = $process.StandardError.ReadToEndAsync()
    $process.WaitForExit()
    $output = @($standardOutputTask.GetAwaiter().GetResult(), $standardErrorTask.GetAwaiter().GetResult()) |
        Where-Object { -not [string]::IsNullOrWhiteSpace($_) }
    [PSCustomObject]@{
        ExitCode = $process.ExitCode
        Output = $output -join [Environment]::NewLine
    }
}

function Test-PrivateIpv4([string]$Address) {
    $parsed = $null
    if (-not [System.Net.IPAddress]::TryParse($Address, [ref]$parsed)) { return $false }
    if ($parsed.AddressFamily -ne [System.Net.Sockets.AddressFamily]::InterNetwork) { return $false }
    if ($parsed.ToString() -ne $Address) { return $false }
    $octets = $Address.Split('.') | ForEach-Object { [int]$_ }
    return $octets[0] -eq 10 -or ($octets[0] -eq 172 -and $octets[1] -ge 16 -and $octets[1] -le 31) -or ($octets[0] -eq 192 -and $octets[1] -eq 168)
}

$repoRoot = (Resolve-Path (Join-Path $PSScriptRoot "..")).Path
$clientJar = Join-Path $PSScriptRoot "satellite-client.jar"
if (-not (Test-Path -LiteralPath $clientJar)) {
    $repoJar = Join-Path $repoRoot "target\satellite-telemetry-monitor-1.0-SNAPSHOT-satellite-client.jar"
    if (Test-Path -LiteralPath $repoJar) { $clientJar = $repoJar }
}
if (-not (Test-Path -LiteralPath $clientJar)) {
    throw "Satellite client jar was not found. Copy satellite-client.jar next to this script. On Laptop 1 it is built at target\satellite-telemetry-monitor-1.0-SNAPSHOT-satellite-client.jar."
}
if (-not (Test-PrivateIpv4 $GroundStationIp)) { throw "GroundStationIp must be a private LAN IPv4 address (10.x, 172.16-31.x or 192.168.x)." }

$javaCommand = Get-Command java.exe,java -ErrorAction SilentlyContinue | Select-Object -First 1
if (-not $javaCommand) { throw "Java 21 is required only for standalone client testing on Laptop 1. Laptops 2, 3 and 4 use the browser dashboard and must not run this script." }
$javaResult = Invoke-CapturedCommand $javaCommand.Source "-version"
$javaVersion = $javaResult.Output
if ($javaResult.ExitCode -ne 0 -or $javaVersion -notmatch '\b21(?:\.\d+)?\b') { throw "Java 21 is required. Found: $($javaVersion.Trim())" }

$tempDirectory = Join-Path ([System.IO.Path]::GetTempPath()) "SatelliteTelemetryMonitor"
[System.IO.Directory]::CreateDirectory($tempDirectory) | Out-Null
$configurationPath = Join-Path $tempDirectory ("device-config-{0}.json" -f [guid]::NewGuid().ToString("N"))
$configuration = [ordered]@{
    satelliteId = $SatelliteId
    groundStationIp = $GroundStationIp
    tcpPort = $TcpPort
    udpPort = $UdpPort
    apiAddress = "http://${GroundStationIp}:$ApiPort"
}
$json = $configuration | ConvertTo-Json -Compress
[System.IO.File]::WriteAllText($configurationPath, $json, (New-Object System.Text.UTF8Encoding($false)))

Write-Host "Starting one standalone protocol-test client on this machine: $SatelliteId"
Write-Host "For the four-laptop browser demo, use the browser dashboard Connect button; satellite clients run on Laptop 1."
Write-Host "Ground Station: $GroundStationIp (TCP $TcpPort, UDP $UdpPort; API $ApiPort)"
Write-Host "Keep this window open. Manual mode sends heartbeats; telemetry is sent when readings are submitted or Simulation mode is enabled."
try {
    & $javaCommand.Source "-Dsatellite.device.config=$configurationPath" -jar $clientJar $SatelliteId
    $exitCode = $LASTEXITCODE
    if ($exitCode -ne 0) {
        Write-Error "Satellite client exited with code $exitCode. Confirm the Ground Station is running and that its Private firewall rules allow this machine."
    }
} finally {
    Remove-Item -LiteralPath $configurationPath -Force -ErrorAction SilentlyContinue
}
