[CmdletBinding()]
param(
    [ValidatePattern('^ledgerlog-bench-[a-z0-9-]+$')]
    [string]$Project = ('ledgerlog-bench-' + (Get-Date -Format 'yyyyMMdd-HHmmss')),
    [string]$Reports = ('../test-results/' + $Project),
    [switch]$Prepared,
    [switch]$Resume
)
$ErrorActionPreference = 'Stop'
Set-Location (Split-Path $PSScriptRoot -Parent)
$env:BENCH_REPORTS = $Reports
$env:BENCH_REWRITE = 'false'
if ($IsLinux -or $IsMacOS) { $env:BENCH_K6_USER="$(id -u):$(id -g)" }
$composeArgs = @('-p',$Project,'-f','compose.test.yaml','-f','benchmarks/compose.yaml')
function Invoke-Bench {
    & docker compose @composeArgs @args
    if ($LASTEXITCODE -ne 0) { throw "Benchmark command failed ($LASTEXITCODE): $($args -join ' ')" }
}
function Invoke-Load($label,$mode) {
    $file="$Reports/$label-$mode.json"
    if ($Resume -and (Test-Path $file)) {
        $result=Get-Content -Raw $file | ConvertFrom-Json
        if ($result.metrics.invalid_results.count -ne 0 -or ($mode -eq 'sustained' -and $result.durationMs -lt 600000) -or
            ($mode -eq 'burst' -and $result.metrics.completed_burst_streams.count -ne 100)) {
            throw "Incomplete $label $mode result. Use a fresh benchmark project."
        }
        return
    }
    Set-Content -LiteralPath "$Reports/workload-status.txt" -Value "$label-$mode"
    Invoke-Bench run --rm --no-deps k6 run --quiet -e "LABEL=$label" -e "MODE=$mode" /bench/workload.js
}
New-Item -ItemType Directory -Force -Path $Reports | Out-Null
if ((Test-Path "$Reports/a-sustained.json") -and !$Resume) { throw 'Choose a fresh report directory and project for a new comparison.' }
if ($Resume -and (Get-Content -Raw "$Reports/machine.json"|ConvertFrom-Json).project -ne $Project) {throw 'Resume requires the original project and reports.'}
if (!$Prepared -and !$Resume) {
    Invoke-Bench up --build -d --wait worker fixtures
    Invoke-Bench exec -T fixtures node /bench/fixtures.mjs seed
}
$machine = [ordered]@{
    project=$Project; timestamp=(Get-Date).ToUniversalTime().ToString('o')
    docker=(& docker info --format '{{.ServerVersion}} / {{.OperatingSystem}} / {{.NCPU}} logical CPUs / {{.MemTotal}} bytes')
    compose=(& docker compose version --short)
    os=[System.Runtime.InteropServices.RuntimeInformation]::OSDescription
}
if ($env:OS -eq 'Windows_NT') {
    $machine.processor=(Get-CimInstance Win32_Processor).Name
    $machine.hostMemoryBytes=(Get-CimInstance Win32_ComputerSystem).TotalPhysicalMemory
}
if (!$Resume) {$machine | ConvertTo-Json | Set-Content "$Reports/machine.json" -Encoding utf8}
$statusFile=Join-Path (Resolve-Path $Reports) 'workload-status.txt'
Set-Content $statusFile 'startup'
$monitor=Start-Job -ArgumentList $Project,$statusFile -ScriptBlock {
    param($project,$statusFile)
    $path=Join-Path (Split-Path $statusFile) 'resources.ndjson'
    while ($true) {
        $phase=Get-Content -LiteralPath $statusFile -ErrorAction SilentlyContinue
        $ids=@(& docker ps --filter "label=com.docker.compose.project=$project" --format '{{.ID}}')
        if ($ids.Count) {
            $stats=@(& docker stats --no-stream --format '{{json .}}' @ids 2>$null | ForEach-Object { $_ | ConvertFrom-Json })
            $pool=& docker exec "$project-fixtures-1" node /bench/observe.mjs connections 2>$null
            $sample=@{utc=[DateTime]::UtcNow.ToString('o');phase=$phase;containers=$stats}
            if ($LASTEXITCODE -eq 0 -and $pool) {$sample.pool=$pool|ConvertFrom-Json}
            $sample|ConvertTo-Json -Depth 5 -Compress|Add-Content -LiteralPath $path -Encoding utf8
        }
        Start-Sleep -Seconds 5
    }
}
try {
    foreach ($label in @('a','b')) {
        $env:BENCH_REWRITE=if ($label -eq 'b') {'true'} else {'false'}
        if (!$Resume -or !(Test-Path "$Reports/$label-sustained.json")) {
            Invoke-Bench up -d --no-deps --force-recreate --wait api fixtures
            Invoke-Bench exec -T fixtures node /bench/observe.mjs reset
            Invoke-Bench run --rm --no-deps profiler JFR.start name=benchmark settings=profile
        }
        Invoke-Load $label 'sustained'
        if (!$Resume -or !(Test-Path "$Reports/jfr-$label.json")) {
            & docker compose @composeArgs exec -T api test -s "/tmp/load-$label.jfr"
            if ($LASTEXITCODE -ne 0) {Invoke-Bench run --rm --no-deps profiler JFR.stop name=benchmark "filename=/tmp/load-$label.jfr"}
            Invoke-Bench run --rm --no-deps --entrypoint sh profiler -ec "jfr -J-Xmx1g print --events jdk.ExecutionSample,jdk.ThreadPark --stack-depth 40 /tmp/load-$label.jfr > /tmp/load-$label.txt"
            Invoke-Bench exec -T fixtures node /bench/observe.mjs jfr $label
        }
        Invoke-Load $label 'burst'
        if (!$Resume -or !(Test-Path "$Reports/sql-$label.json")) {Invoke-Bench exec -T fixtures node /bench/observe.mjs snapshot $label}
        Invoke-Load $label 'search'
        if (!$Resume -or !(Test-Path "$Reports/plans-$label.json")) {Invoke-Bench exec -T fixtures node /bench/observe.mjs plans $label}
        Invoke-Load $label 'verify'
    }
    Set-Content $statusFile 'b-recovery'
    if (!$Resume -or !(Test-Path "$Reports/recovery-b.json")) {Invoke-Bench exec -T fixtures node /bench/fixtures.mjs recover b}
    Set-Content $statusFile 'corpus-audit'
    if (!$Resume -or !(Test-Path "$Reports/corpus-audit.json")) {Invoke-Bench exec -T fixtures node /bench/fixtures.mjs audit}
} finally {
    Stop-Job $monitor
    Receive-Job $monitor -ErrorAction Continue
    Remove-Job $monitor
}
Invoke-Bench exec -T fixtures node /bench/summary.mjs
Invoke-Bench exec -T fixtures node /bench/observe.mjs storage
Set-Content $statusFile 'complete'
Write-Output "Benchmark results in $Reports. Disposable Compose project: $Project"

