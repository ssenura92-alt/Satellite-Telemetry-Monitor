param(
    [Parameter(Mandatory = $true)][string]$JarPath,
    [ValidateRange(1, 65535)][int]$TcpPort = 6000,
    [ValidateRange(1, 65535)][int]$UdpPort = 5001,
    [ValidateRange(1, 65535)][int]$ApiPort = 8080
)

$ErrorActionPreference = "Stop"
$javaCommand = Get-Command java.exe,java -ErrorAction SilentlyContinue | Select-Object -First 1
if (-not $javaCommand) { throw "Java 21 was not found on PATH." }

Write-Host "Starting Ground Station with TCP $TcpPort, UDP $UdpPort and REST/SSE HTTP $ApiPort."
Write-Host "Satellite clients are managed by the browser-demo launcher through the Ground Station supervisor."
& $javaCommand.Source "-Dsatellite.tcp.port=$TcpPort" "-Dsatellite.udp.port=$UdpPort" "-DAPI_PORT=$ApiPort" -jar $JarPath
$exitCode = $LASTEXITCODE
if ($exitCode -ne 0) {
    Write-Host "Ground Station exited with code $exitCode. Review the error above."
}
exit $exitCode
