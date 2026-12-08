# Disposable MinIO object-loss check, followed by verification with the entire stack stopped.
$ErrorActionPreference='Stop'
$PSNativeCommandUseErrorActionPreference=$false
Push-Location (Split-Path $PSScriptRoot -Parent)
$previousProject=$env:COMPOSE_PROJECT_NAME
$previousPort=$env:LEDGERLOG_PORT
$project='ledgerlog-archive-'+[guid]::NewGuid().ToString('N').Substring(0,12)
function Stack {
    & docker compose -p $project -f compose.yaml @args
    if ($LASTEXITCODE) { throw "Compose failed during $($args[0])" }
}
function Post([string]$path,$body) {
    Invoke-RestMethod "$api/$path" -Method Post -ContentType 'application/json' -WebSession $browser -Headers $headers -Body (ConvertTo-Json $body)
}
try {
    $env:COMPOSE_PROJECT_NAME=$project
    $env:LEDGERLOG_PORT='0'
    $jar=(Resolve-Path 'libraries/archive/target/archive-0.1.0-cli.jar').Path
    $out=New-Item -ItemType Directory -Path "../test-results/$project"
    Stack up --build -d --wait frontend worker
    Stack build demo
    $api='http://'+(Stack port frontend 8080).Trim()+'/api/v1'
    $key=(Stack run --rm -T --no-deps demo init).Trim()
    $csrf=Invoke-RestMethod "$api/auth/csrf" -SessionVariable browser
    $password=(Stack run --rm -T --no-deps --entrypoint cat migrate /run/bootstrap/bootstrap.password).Trim()
    Invoke-RestMethod "$api/auth/login" -Method Post -WebSession $browser -Headers @{$csrf.headerName=$csrf.token} -Body @{username='admin';password=$password} | Out-Null
    Remove-Variable password
    $csrf=Invoke-RestMethod "$api/auth/csrf" -WebSession $browser
    $headers=@{$csrf.headerName=$csrf.token;'X-Organization-Id'='local'}
    $app=Post applications @{applicationId='archive-fixture'}
    $path="applications/$($app.id)"
    $stream=Post "$path/streams" @{streamId='transactions'}
    Post "$path/keys" @{streamId='transactions';keyId='demo-key-1';publicKey=$key} | Out-Null
    (Post "$path/credentials" @{streamIds=@('transactions')}).token | docker compose -p $project -f compose.yaml run --rm -T --no-deps demo token
    if ($LASTEXITCODE) { throw 'Demo provisioning failed' }
    Stack run --rm -T --no-deps -e DEMO_APPLICATION=archive-fixture -e DEMO_EVENTS=2 demo run
    $job=Post 'verification/jobs' @{streamId=$stream.id;kind='FULL'}
    $until=[datetime]::UtcNow.AddMinutes(2)
    do {
        $result=(Invoke-RestMethod "$api/verification/jobs/$($job.id)" -WebSession $browser -Headers $headers).result
        if ($result) { break }
        Start-Sleep -Seconds 2
    } while ([datetime]::UtcNow -lt $until)
    if ($result.outcome -ne 'VERIFIED' -or $result.boundarySeq -ne 2) { throw 'Missing verified boundary' }
    $segment=Post archives @{streamId=$stream.id;firstSequence=1;lastSequence=2}
    $route="archives/$($segment.id)/verify"
    if ((Post $route @{}).outcome -ne 'VERIFIED') {throw 'Archive failed its baseline check'}
    $bundle=Join-Path $out.FullName 'segment.zip'
    Invoke-WebRequest "$api/exports" -Method Post -WebSession $browser -Headers $headers -ContentType 'application/json' -Body (@{archiveId=$segment.id}|ConvertTo-Json) -OutFile $bundle
    $trust=Join-Path $out.FullName 'trust'
    ./tools/copy-archive-trust.ps1 -Organization local -Application archive-fixture -Stream transactions -FirstSequence 1 -Destination $trust
    # This exact path is the two-record fixture created in the new, randomly named project.
    $expected='archives/bG9jYWw/YXJjaGl2ZS1maXh0dXJl/dHJhbnNhY3Rpb25z/1-2.zip'
    if ($segment.objectKey -cne $expected -or !$segment.objectVersion -or (Get-FileHash $bundle).Hash.ToLowerInvariant() -ne $segment.archiveDigest) {
        throw 'Fixture identity mismatch'
    }
    $removeVersion=@'
set -eu
mc alias set fixture http://minio:9000 ledgerlog-owner "$(cat /run/owner/password)" >/dev/null
mc rm --version-id "$1" "fixture/ledgerlog-trust/$2"
'@
    Stack run --rm -T --no-deps --entrypoint sh storage-init -ec ($removeVersion.Replace("`r`n","`n")) fixture $segment.objectVersion $expected
    $failure=Invoke-WebRequest "$api/$route" -Method Post -WebSession $browser -Headers $headers -ContentType 'application/json' -Body '{}' -SkipHttpErrorCheck
    if ($failure.StatusCode -ne 422 -or ($failure.Content|ConvertFrom-Json).code -ne 'ARCHIVE_MISMATCH') {throw 'Missing object was not detected'}
    Stack stop
    $cliArgs=@('verify','--archive',$bundle,'--trusted-keys',"$trust/trusted-keys.json",'--checkpoints',"$trust/checkpoints.json")
    & java -jar $jar @cliArgs
    if ($LASTEXITCODE) {throw 'Offline export verification failed'}
    $corrupt=[IO.File]::ReadAllBytes($bundle)
    $corrupt[40]=$corrupt[40] -bxor 1
    $cliArgs[2]=Join-Path $out.FullName 'altered.zip'
    [IO.File]::WriteAllBytes($cliArgs[2],$corrupt)
    & java -jar $jar @cliArgs
    if ($LASTEXITCODE -ne 1) {throw 'Altered offline export passed'}
    "PASS missing MinIO version rejected; stopped-stack export verified; altered export rejected" | Tee-Object -FilePath "$out/result.txt"
} finally {
    try { Stack down --volumes --remove-orphans } finally {
        $env:COMPOSE_PROJECT_NAME=$previousProject
        $env:LEDGERLOG_PORT=$previousPort
        Pop-Location
    }
}
