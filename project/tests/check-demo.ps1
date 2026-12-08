# Producer recovery check in a dedicated Compose project. Its volumes survive the check.
$ErrorActionPreference = 'Stop'
$PSNativeCommandUseErrorActionPreference = $false
Push-Location (Split-Path $PSScriptRoot -Parent)
$oldPort = $env:LEDGERLOG_PORT
try {
    $env:LEDGERLOG_PORT = '0'
    $project = 'ledgerlog-producer-test'
    function Invoke-Stack {
        & docker compose -p $project -f compose.yaml @args
        if ($LASTEXITCODE -ne 0) { throw "Compose failed during $($args[0])" }
    }

    Invoke-Stack up --build -d --wait frontend
    Invoke-Stack build demo
    $address = (Invoke-Stack port frontend 8080).Trim()
    $api = "http://$address/api/v1"
    $publicKey = (Invoke-Stack run --rm -T --no-deps demo init).Trim()
    $csrf = Invoke-RestMethod "$api/auth/csrf" -SessionVariable browser
    $headers = @{ $csrf.headerName = $csrf.token }
    $password = (Invoke-Stack run --rm -T --no-deps --entrypoint cat migrate /run/bootstrap/bootstrap.password).Trim()
    try {
        Invoke-RestMethod "$api/auth/login" -Method Post -WebSession $browser -Headers $headers -Body @{username='admin'; password=$password} | Out-Null
    } finally { Remove-Variable password }
    $csrf = Invoke-RestMethod "$api/auth/csrf" -WebSession $browser
    $headers = @{ $csrf.headerName = $csrf.token; 'X-Organization-Id' = 'local' }
    $request = @{ WebSession=$browser; Headers=$headers; ContentType='application/json'; Method='Post' }
    $runId = [guid]::NewGuid().ToString('N')
    $appName = "demo-$runId"
    $streamName = "orders-$runId"
    $app = Invoke-RestMethod "$api/applications" @request -Body (@{applicationId=$appName} | ConvertTo-Json)
    $path = "$api/applications/$($app.id)"
    $stream = Invoke-RestMethod "$path/streams" @request -Body (@{streamId=$streamName} | ConvertTo-Json)
    Invoke-RestMethod "$path/keys" @request -Body (@{streamId=$streamName; keyId='demo-key-1'; publicKey=$publicKey} | ConvertTo-Json) | Out-Null
    $issued = Invoke-RestMethod "$path/credentials" @request -Body (@{streamIds=@($streamName)} | ConvertTo-Json)
    $issued.token | & docker compose -p $project -f compose.yaml run --rm -T --no-deps demo token
    if ($LASTEXITCODE -ne 0) { throw 'Could not provision demo credential' }
    $runArgs = @('run','--rm','-T','--no-deps','-e',"DEMO_APPLICATION=$appName",'-e',"DEMO_STREAMS=$streamName",'-e','DEMO_EVENTS=2','-e','DEMO_RATE=20')

    # The first container commits two records to SQLite and times out awaiting the unavailable endpoint.
    & docker compose -p $project -f compose.yaml @runArgs -e 'DEMO_ENDPOINT=http://127.0.0.1:1/api/v1/logs' demo run
    if ($LASTEXITCODE -eq 0) { throw 'Expected the disconnected producer to report pending delivery' }
    $auth = @{Authorization="Bearer $($issued.token)"}
    $headUrl = "$api/streams/$($stream.id)/head"
    if ((Invoke-RestMethod $headUrl -Headers $auth).sequence -ne 0) { throw 'Disconnected events reached the server' }

    Invoke-Stack @runArgs demo run
    $head = Invoke-RestMethod $headUrl -Headers $auth
    if ($head.sequence -ne 4) { throw 'Expected two restored events and two new events' }
    [guid]$streamPk = $stream.id
    $sql = "select count(*),max(sequence_no),(select record_hash from log_records where stream_pk='$streamPk' and sequence_no=4) from log_records where stream_pk='$streamPk'"
    $stored = (Invoke-Stack exec -T postgres psql -X -A -t -v ON_ERROR_STOP=1 -U ledgerlog_owner -d ledgerlog -c $sql).Trim()
    if ($stored -ne "4|4|$($head.headHash)") { throw 'PostgreSQL evidence differs from the acknowledged head' }
    Write-Output 'PASS Four signed records persisted through the demo restart and the committed head matches PostgreSQL.'
} finally {
    $env:LEDGERLOG_PORT = $oldPort
    Pop-Location
}
