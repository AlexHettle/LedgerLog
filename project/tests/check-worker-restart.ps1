# Worker process recovery in a dedicated, disposable Compose project.
$ErrorActionPreference = 'Stop'
$PSNativeCommandUseErrorActionPreference = $false
Push-Location (Split-Path $PSScriptRoot -Parent)
function Invoke-Stack {
    & docker compose -p ledgerlog-worker-test -f compose.test.yaml @args
    if ($LASTEXITCODE -ne 0) { throw "Worker acceptance failed during Compose $($args[0])" }
}
function Read-Fixture([string]$query) {
    return ((Invoke-Stack exec -T postgres psql -XAt -v ON_ERROR_STOP=1 -U ledgerlog_owner -d ledgerlog -c $query) -join '').Trim()
}
function Wait-Value([string]$query, [string]$expected, [int]$seconds) {
    $deadline = [DateTime]::UtcNow.AddSeconds($seconds)
    do {
        if ((Read-Fixture $query) -eq $expected) { return }
        Start-Sleep -Milliseconds 250
    } while ([DateTime]::UtcNow -lt $deadline)
    throw "Timed out waiting for $expected"
}
$run = [guid]::NewGuid().ToString('N')
$job = [guid]::NewGuid()
$blocker = "recovery_$run"
$hasBlocker = $false
$restartNeeded = $false
try {
    Invoke-Stack up --build -d --wait frontend worker
    Invoke-Stack run --build --rm --no-deps -e "LEDGERLOG_VERIFY_APP=$run" --entrypoint mvn test-suite -o -B -ntp -f /suite/backend/pom.xml '-Dtest=RegistrationStackIT#sdkSubmissionThroughNginxAdvancesThePersistedHead' test
    $scope = Read-Fixture "select scope_key from verification_streams where organization_id='local' and application_id='$run' and stream_id='orders'"
    if ($scope -notmatch '^[0-9a-f]{64}$') { throw 'Expected the verified synthetic stream' }
    Invoke-Stack stop worker
    $restartNeeded = $true
    # Hold only the acceptance database's checkpoint table until the replacement worker is needed.
    Invoke-Stack exec -d -T postgres env "PGAPPNAME=$blocker" psql -X -v ON_ERROR_STOP=1 -U ledgerlog_owner -d ledgerlog -c 'begin; lock table integrity_checkpoints in access exclusive mode; select pg_sleep(120); rollback'
    $hasBlocker = $true
    Wait-Value "select count(*) from pg_locks l join pg_stat_activity a on l.pid=a.pid where a.application_name='$blocker' and l.relation='integrity_checkpoints'::regclass and l.granted" '1' 10
    Read-Fixture "insert into verification_jobs(id,scope_key,kind,state,created_ms,due_ms) values('$job','$scope','FULL','PENDING',0,-1)" | Out-Null
    Invoke-Stack start worker
    Wait-Value "select state from verification_jobs where id='$job'" 'RUNNING' 60
    Invoke-Stack kill -s SIGKILL worker
    Wait-Value "select count(*) from verification_jobs where id='$job' and state='RUNNING' and attempts=1 and token is not null" '1' 5
    Wait-Value "select count(*) from verification_results where job_id='$job'" '0' 5
    Read-Fixture "select pg_terminate_backend(pid) from pg_stat_activity where application_name='$blocker'" | Out-Null
    $hasBlocker = $false
    Invoke-Stack start worker
    $restartNeeded = $false
    Wait-Value "select j.state,r.outcome,r.checked_count,j.attempts from verification_jobs j join verification_results r on r.job_id=j.id where j.id='$job'" 'COMPLETED|VERIFIED|2|2' 120
    Wait-Value "select count(*) from integrity_checkpoints where scope_key='$scope' and sequence_no=2" '1' 5
    Write-Output 'PASS A replacement worker verified both records after lease expiry and retained one checkpoint at sequence two.'
} finally {
    try {
        if ($hasBlocker) { Read-Fixture "select pg_terminate_backend(pid) from pg_stat_activity where application_name='$blocker'" | Out-Null }
        if ($restartNeeded) { Invoke-Stack start worker }
    } finally { Pop-Location }
}
