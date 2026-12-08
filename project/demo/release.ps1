# Run from any directory with Docker Compose and PowerShell 7.
[CmdletBinding()]
param()
$ErrorActionPreference = 'Stop'
$PSNativeCommandUseErrorActionPreference = $false
Push-Location (Split-Path $PSScriptRoot -Parent)
$project = 'ledgerlog-release-' + [guid]::NewGuid().ToString('N').Substring(0,12)
$previousPort = $env:LEDGERLOG_PORT
$previousOutput = $env:LEDGERLOG_DEMO_OUTPUT
$stack = @('compose','-p',$project,'-f','compose.yaml','-f','demo/compose.release.yaml')
function Stack {
    & docker @stack @args
    if ($LASTEXITCODE -ne 0) { throw "Compose failed during $($args[0])" }
}
function Query([string]$sql) {
    $rows = $sql | & docker @stack exec -T postgres psql -XAtq -v ON_ERROR_STOP=1 -U ledgerlog_owner -d ledgerlog
    if ($LASTEXITCODE -ne 0) { throw 'Fixture database assertion failed' }
    return $rows
}
function Post([string]$route, $body) {
    Invoke-RestMethod "$api/$route" -WebSession $browser -Headers $headers -Method Post -ContentType 'application/json' -Body (ConvertTo-Json $body)
}
function Read-Api([string]$route) {
    Invoke-RestMethod "$api/$route" -WebSession $browser -Headers $headers
}
function Scan([string]$expected,[int]$sequence) {
    $job = Post 'verification/jobs' @{streamId=$stream; kind='FULL'}
    $deadline = [datetime]::UtcNow.AddMinutes(2)
    do {
        $result = (Read-Api "verification/jobs/$($job.id)").result
        if ($null -ne $result) { break }
        Start-Sleep -Seconds 1
    } while ([datetime]::UtcNow -lt $deadline)
    if ($result.outcome -ne $expected) { throw "Expected $expected, observed $($result.outcome)" }
    if ($expected -eq 'VERIFIED') {
        if ($result.boundarySeq -ne $sequence -or !$result.checkpointDigest) { throw 'Missing baseline checkpoint' }
    } elseif ($result.failureSeq -ne $sequence) { throw 'Unexpected failure sequence' }
    return $result
}
try {
    $env:LEDGERLOG_PORT = '0'
    $output = New-Item -Type Directory -Path "../test-results/$project" -Force
    $env:LEDGERLOG_DEMO_OUTPUT = $output.FullName
    Write-Host "Starting isolated project $project. Evidence directory $output"
    Stack up --build -d --wait frontend worker
    Stack build demo demo-browser
    $api = 'http://' + (Stack port frontend 8080).Trim() + '/api/v1'
    $publicKey = (Stack run --rm -T --no-deps demo init).Trim()
    $csrf = Invoke-RestMethod "$api/auth/csrf" -SessionVariable browser
    $password = (Stack run --rm -T --no-deps --entrypoint cat migrate /run/bootstrap/bootstrap.password).Trim()
    Invoke-RestMethod "$api/auth/login" -Method Post -WebSession $browser -Headers @{$csrf.headerName=$csrf.token} -Body @{username='admin';password=$password} | Out-Null
    Remove-Variable password
    $csrf = Invoke-RestMethod "$api/auth/csrf" -WebSession $browser
    $headers = @{$csrf.headerName=$csrf.token; 'X-Organization-Id'='local'}
    $app = Post applications @{applicationId='payment-service'}
    $path = "applications/$($app.id)"
    [guid]$stream = (Post "$path/streams" @{streamId='transactions'}).id
    Post "$path/keys" @{streamId='transactions';keyId='demo-key-1'; publicKey=$publicKey} | Out-Null
    (Post "$path/credentials" @{streamIds=@('transactions')}).token | & docker @stack run --rm -T --no-deps demo token
    if ($LASTEXITCODE -ne 0) { throw 'Producer credential provisioning failed' }

    $listener = (Stack run -d --no-deps demo-browser live).Trim()
    $deadline = [datetime]::UtcNow.AddMinutes(2)
    while (!(Test-Path "$output/listening")) {
        if ([datetime]::UtcNow -gt $deadline -or (docker inspect -f '{{.State.Running}}' $listener) -ne 'true') {
            docker logs $listener
            throw 'Browser did not open the live stream'
        }
        Start-Sleep -Seconds 1
    }
    Stack run --rm -T --no-deps -e DEMO_APPLICATION=payment-service -e DEMO_EVENTS=3 -e DEMO_RATE=5 demo run
    if ((docker wait $listener) -ne '0') { docker logs $listener; throw 'Live browser check failed' }
    $baseline = Scan 'VERIFIED' 3
    [guid]$record = Query "select id from log_records where stream_pk='$stream' and sequence_no=1 and event='PAYMENT_PROCESSED' and payload->>'amount'='50000'"
    $changed = Query "update log_records set payload=jsonb_set(payload,'{amount}','5000') where stream_pk='$stream' and id='$record' and payload->>'synthetic'='true' returning sequence_no"
    if ($changed -ne '1') { throw 'Expected one synthetic payment' }

    $deadline = [datetime]::UtcNow.AddMinutes(2)
    do {
        $alert = (Read-Api 'violations') | Where-Object { $_.category -eq 'PROJECTION_MISMATCH' -and $_.recordId -eq "$record" } | Select-Object -First 1
        if ($alert) { break }
        Start-Sleep -Seconds 2
    } while ([datetime]::UtcNow -lt $deadline)
    if (!$alert) { throw 'Scheduled scan did not report the changed payment' }
    $evidence = Read-Api "logs/$record"
    if (($evidence.canonicalText | ConvertFrom-Json).payload.amount -ne 50000 -or ($evidence.projectedPayload | ConvertFrom-Json).amount -ne 5000) {
        throw 'Signed and projected evidence did not match the fixture'
    }
    Stack run --rm -T --no-deps demo-browser "$record"
    $restored = Query "update log_records set payload=jsonb_set(payload,'{amount}','50000') where stream_pk='$stream' and id='$record' and payload->>'amount'='5000' returning sequence_no"
    if ($restored -ne '1') { throw 'Payment fixture restore failed' }
    $null = Scan 'VERIFIED' 3
    # Rewind only the new fixture. Its externally witnessed checkpoint stays at three.
    $changed = @(Query @"
begin;
select sequence_no from stream_heads where stream_pk='$stream' and sequence_no=3 for update;
delete from log_records where stream_pk='$stream' and sequence_no=3 and payload->>'synthetic'='true' returning sequence_no;
update stream_heads set sequence_no=2,head_hash=(select record_hash from log_records where stream_pk='$stream' and sequence_no=2)
 where stream_pk='$stream' and sequence_no=3 returning sequence_no;
commit;
"@)
    if (($changed -join ',') -ne '3,3,2') { throw 'Tail fixture did not match expected stream state' }
    $tail = Scan 'CHECKPOINT_MISMATCH' 3
    $tailAlert = (Read-Api 'violations') | Where-Object { $_.category -eq 'CHECKPOINT_MISMATCH' -and $_.sequenceNo -eq 3 }
    if (!$tailAlert) { throw 'Missing tail incident' }
    [ordered]@{application='payment-service'; stream='transactions'; liveEvent='PAYMENT_PROCESSED'; currency='USD';
        signedAmount=50000; indexedAmount=5000; scheduledFinding=$alert.category; checkpoint=$baseline.checkpointDigest;
        remainingHead=2; missingSequence=$tail.failureSeq; tailFinding=$tail.outcome} |
        ConvertTo-Json | Set-Content "$output/summary.json"
    Write-Host "PASS Live delivery, signed evidence, scheduled alert and checkpointed tail. Output $output"
} finally {
    try { if ($env:LEDGERLOG_DEMO_OUTPUT) { Stack down --volumes --remove-orphans } }
    finally {
        $env:LEDGERLOG_PORT = $previousPort
        $env:LEDGERLOG_DEMO_OUTPUT = $previousOutput
        Pop-Location
    }
}
