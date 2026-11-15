param(
    [ValidateRange(1, 65535)][int]$TcpPort = 6000,
    [ValidateRange(1, 65535)][int]$UdpPort = 5001,
    [ValidateRange(1, 65535)][int]$ApiPort = 8080,
    [ValidateRange(1, 65535)][int]$FrontendPort = 8443,
    [switch]$SkipBuild,
    [switch]$NoBrowser
)

$ErrorActionPreference = "Stop"
$repoRoot = (Resolve-Path (Join-Path $PSScriptRoot "..")).Path
$frontendRoot = Join-Path $repoRoot "frontend"
$stationJar = Join-Path $repoRoot "target\satellite-telemetry-monitor-1.0-SNAPSHOT.jar"
$satelliteJar = Join-Path $repoRoot "target\satellite-telemetry-monitor-1.0-SNAPSHOT-satellite-client.jar"

function Find-CommandPath([string[]]$Names) {
    $command = Get-Command $Names -ErrorAction SilentlyContinue | Select-Object -First 1
    if ($command) { return $command.Source }
    return $null
}

function Find-MavenPath {
    $commandPath = Find-CommandPath @("mvn.cmd", "mvn")
    if ($commandPath) { return $commandPath }
    $wrapperRoot = Join-Path $env:USERPROFILE ".m2\wrapper\dists"
    if (Test-Path -LiteralPath $wrapperRoot) {
        $cached = Get-ChildItem -LiteralPath $wrapperRoot -Filter mvn.cmd -File -Recurse -ErrorAction SilentlyContinue | Select-Object -First 1
        if ($cached) { return $cached.FullName }
    }
    throw "Maven 3.9.x was not found on PATH or in the Maven wrapper cache."
}

function Invoke-CapturedCommand([string]$CommandPath, [string]$Arguments) {
    $startInfo = New-Object System.Diagnostics.ProcessStartInfo
    $extension = [System.IO.Path]::GetExtension($CommandPath).ToLowerInvariant()
    if ($extension -eq ".cmd" -or $extension -eq ".bat") {
        $startInfo.FileName = $env:ComSpec
        $startInfo.Arguments = '/d /s /c ""{0}" {1}"' -f $CommandPath, $Arguments
    } else {
        $startInfo.FileName = $CommandPath
        $startInfo.Arguments = $Arguments
    }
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

function Get-PortUsers([string]$Protocol, [int]$Port) {
    if ($Protocol -eq "TCP") {
        $endpoints = @(Get-NetTCPConnection -State Listen -LocalPort $Port -ErrorAction SilentlyContinue)
    } else {
        $endpoints = @(Get-NetUDPEndpoint -LocalPort $Port -ErrorAction SilentlyContinue)
    }
    foreach ($endpoint in $endpoints) {
        $ownerId = [int]$endpoint.OwningProcess
        $owner = Get-Process -Id $ownerId -ErrorAction SilentlyContinue
        $ownerName = if ($owner) { $owner.ProcessName } else { "unknown" }
        "${Protocol}:$Port PID=$ownerId Process=$ownerName"
    }
    if ($endpoints.Count -gt 0) { return }

    $netstatPath = Find-CommandPath @("netstat.exe", "netstat")
    if (-not $netstatPath) { return }
    foreach ($line in (& $netstatPath -ano -p $Protocol.ToLowerInvariant())) {
        $parts = @($line.Trim() -split '\s+' | Where-Object { $_ })
        if ($parts.Count -lt 4 -or $parts[0] -ne $Protocol) { continue }
        if ($Protocol -eq "TCP" -and ($parts.Count -lt 5 -or $parts[3] -ne "LISTENING")) { continue }
        $localAddress = [System.Text.RegularExpressions.Regex]::Match($parts[1], ':(\d+)$')
        if (-not $localAddress.Success -or [int]$localAddress.Groups[1].Value -ne $Port) { continue }
        $ownerId = 0
        if (-not [int]::TryParse($parts[-1], [ref]$ownerId)) { continue }
        $owner = Get-Process -Id $ownerId -ErrorAction SilentlyContinue
        $ownerName = if ($owner) { $owner.ProcessName } else { "unknown" }
        "${Protocol}:$Port PID=$ownerId Process=$ownerName"
    }
}

function Test-PortBound([string]$Protocol, [int]$Port) {
    if ($Protocol -eq "TCP") {
        $bound = Get-NetTCPConnection -State Listen -LocalPort $Port -ErrorAction SilentlyContinue | Select-Object -First 1
    } else {
        $bound = Get-NetUDPEndpoint -LocalPort $Port -ErrorAction SilentlyContinue | Select-Object -First 1
    }
    if ($bound) { return $true }
    $users = @(Get-PortUsers $Protocol $Port)
    return $users.Count -gt 0
}

if ($TcpPort -eq $ApiPort -or $TcpPort -eq $FrontendPort -or $ApiPort -eq $FrontendPort) {
    throw "TCP Ground Station, REST API and frontend ports must be different."
}

$conflicts = @(
    Get-PortUsers "TCP" $TcpPort
    Get-PortUsers "UDP" $UdpPort
    Get-PortUsers "TCP" $ApiPort
    Get-PortUsers "TCP" $FrontendPort
)
if ($conflicts.Count -gt 0) {
    throw "Required ports are already in use. No processes were stopped:`n$($conflicts -join "`n")`nClose the owning application yourself or choose unused port values."
}

$javaPath = Find-CommandPath @("java.exe", "java")
if (-not $javaPath) { throw "Java 21 was not found on PATH. Install Java 21 on the Ground Station laptop." }
$javaResult = Invoke-CapturedCommand $javaPath "-version"
$javaVersion = $javaResult.Output
if ($javaResult.ExitCode -ne 0 -or $javaVersion -notmatch '\b21(?:\.\d+)?\b') { throw "Java 21 is required. Found: $($javaVersion.Trim())" }

$nodePath = Find-CommandPath @("node.exe", "node")
if (-not $nodePath) { throw "Node.js 22 is required on the Ground Station laptop." }
$nodeVersion = (& $nodePath --version).Trim()
if ($nodeVersion -notmatch '^v?(\d+)\.' -or [int]$Matches[1] -lt 22) { throw "Node.js 22 or later is required. Found $nodeVersion." }
$pnpmPath = Find-CommandPath @("pnpm.cmd", "pnpm")
if (-not $pnpmPath) { throw "pnpm was not found on PATH. Install pnpm 10 for the frontend." }
$mavenPath = Find-MavenPath
$mavenResult = Invoke-CapturedCommand $mavenPath "-version"
$mavenVersion = $mavenResult.Output
if ($mavenResult.ExitCode -ne 0 -or $mavenVersion -notmatch 'Java version:\s*21(?:\.|\s)') {
    throw "Maven must run with Java 21. Check JAVA_HOME and the Maven installation. Output:`n$mavenVersion"
}

if (-not (Test-Path -LiteralPath (Join-Path $frontendRoot "node_modules"))) {
    Write-Host "Installing locked frontend dependencies."
    Push-Location $frontendRoot
    try {
        & $pnpmPath install --frozen-lockfile
        if ($LASTEXITCODE -ne 0) { throw "pnpm install failed with exit code $LASTEXITCODE." }
    } finally {
        Pop-Location
    }
}

if (-not $SkipBuild) {
    Write-Host "Building the Ground Station and standalone satellite client jars."
    Push-Location $repoRoot
    try {
        & $mavenPath -DskipTests package
        if ($LASTEXITCODE -ne 0) { throw "Maven package failed with exit code $LASTEXITCODE." }
    } finally {
        Pop-Location
    }
}

if (-not (Test-Path -LiteralPath $stationJar)) { throw "Ground Station jar not found: $stationJar. Run Maven package or omit -SkipBuild." }
if (-not (Test-Path -LiteralPath $satelliteJar)) { throw "Standalone satellite client jar not found: $satelliteJar. Run Maven package or omit -SkipBuild." }

$serverRunner = Join-Path $PSScriptRoot "run-ground-station.ps1"
$frontendRunner = Join-Path $PSScriptRoot "run-frontend.ps1"
$powerShellPath = Join-Path $env:WINDIR "System32\WindowsPowerShell\v1.0\powershell.exe"
if (-not (Test-Path -LiteralPath $powerShellPath)) { $powerShellPath = Find-CommandPath @("powershell.exe", "powershell") }
if (-not $powerShellPath) { throw "Windows PowerShell was not found to open the service consoles." }
$serverArguments = "-NoExit -NoProfile -ExecutionPolicy Bypass -File `"$serverRunner`" -JarPath `"$stationJar`" -TcpPort $TcpPort -UdpPort $UdpPort -ApiPort $ApiPort"
$serverProcess = Start-Process -FilePath $powerShellPath -ArgumentList $serverArguments -WorkingDirectory $repoRoot -PassThru -WindowStyle Normal
Write-Host "Ground Station console opened (PowerShell PID $($serverProcess.Id)). Waiting for TCP, UDP and REST listeners..."

$deadline = [DateTime]::UtcNow.AddSeconds(60)
do {
    $ready = (Test-PortBound "TCP" $TcpPort) -and (Test-PortBound "UDP" $UdpPort) -and (Test-PortBound "TCP" $ApiPort)
    if ($ready) { break }
    Start-Sleep -Milliseconds 500
} while ([DateTime]::UtcNow -lt $deadline)
if (-not $ready) { throw "Ground Station listeners did not become ready within 60 seconds. Review the Ground Station console; it was left open and no process was terminated." }

$frontendArguments = "-NoExit -NoProfile -ExecutionPolicy Bypass -File `"$frontendRunner`" -FrontendPort $FrontendPort -ApiPort $ApiPort"
$frontendProcess = Start-Process -FilePath $powerShellPath -ArgumentList $frontendArguments -WorkingDirectory $frontendRoot -PassThru -WindowStyle Normal
Write-Host "Frontend console opened (PowerShell PID $($frontendProcess.Id)). Waiting for HTTP listener..."
$deadline = [DateTime]::UtcNow.AddSeconds(30)
do {
    $frontendReady = Test-PortBound "TCP" $FrontendPort
    if ($frontendReady) { break }
    Start-Sleep -Milliseconds 500
} while ([DateTime]::UtcNow -lt $deadline)
if (-not $frontendReady) { throw "Frontend did not listen within 30 seconds. Review its console; no process was terminated." }

Write-Host "Ground Station API: http://localhost:$ApiPort/api/v1/dashboard"
Write-Host "Ground Station dashboard: http://localhost:$FrontendPort/"
Write-Host "Laptop 2, 3 and 4 satellite dashboard: http://<LAPTOP-1-LAN-IP>:$FrontendPort/?mode=satellite"
Write-Host "No satellite clients were started. Each satellite browser must select its ID and click Connect."
Write-Host "Connected SAT-01, SAT-02 and SAT-03 clients run independently on Laptop 1 through the Ground Station supervisor."
Write-Host "Browser traffic uses TCP $FrontendPort only; browser clients do not connect to satellite TCP $TcpPort or UDP $UdpPort."
Write-Host "Keep both service windows open. Opening a satellite dashboard does not register or connect a client."
if (-not $NoBrowser) { Start-Process "http://localhost:$FrontendPort/" }
