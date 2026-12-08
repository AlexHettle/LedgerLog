# Run only against the approved deployment. Creates a retained synthetic audit stream.
[CmdletBinding()]
param(
    [Parameter(Mandatory)][uri]$Console,
    [Parameter(Mandatory)][string]$Bucket,
    [Parameter(Mandatory)][string]$Region,
    [Parameter(Mandatory)][string]$DemoImage,
    [Parameter(Mandatory)][pscredential]$Admin
)
$ErrorActionPreference = 'Stop'
if ($Console.Scheme -ne 'https' -or $Console.UserInfo -or $Console.AbsolutePath -ne '/' -or $Console.Query -or $Console.Fragment) {
    throw 'Supply the HTTPS console origin.'
}
$api = $Console.GetLeftPart([UriPartial]::Authority) + '/api/v1'
$id = [guid]::NewGuid().ToString('N')
$appName = "cloud-smoke-$id"
$volume = "ledgerlog-smoke-$id"
$file = Join-Path ([IO.Path]::GetTempPath()) "$id.checkpoint"
function Producer {
    & docker run --pull never --rm -i -v "${volume}:/state" @args
    if ($LASTEXITCODE) { throw 'Synthetic producer failed' }
}
function Post([string]$path, $body) {
    Invoke-RestMethod "$api/$path" -Method Post -WebSession $session -Headers $headers -ContentType 'application/json' -Body (ConvertTo-Json $body)
}
function Read-Api([string]$path) {
    Invoke-RestMethod "$api/$path" -WebSession $session -Headers $headers
}
try {
    $csrf = Invoke-RestMethod "$api/auth/csrf" -SessionVariable session
    Invoke-RestMethod "$api/auth/login" -Method Post -WebSession $session -Headers @{$csrf.headerName=$csrf.token} -Body @{username=$Admin.UserName;password=$Admin.GetNetworkCredential().Password} | Out-Null
    $csrf = Invoke-RestMethod "$api/auth/csrf" -WebSession $session
    $headers = @{$csrf.headerName=$csrf.token; 'X-Organization-Id'='local'}
    $key = (Producer $DemoImage init).Trim()
    $app = Post applications @{applicationId=$appName}
    $path = "applications/$($app.id)"
    $stream = Post "$path/streams" @{streamId='transactions'}
    Post "$path/keys" @{streamId='transactions';keyId='demo-key-1';publicKey=$key} | Out-Null
    $issued = Post "$path/credentials" @{streamIds=@('transactions')}
    $issued.token | docker run --pull never --rm -i -v "${volume}:/state" $DemoImage token
    if ($LASTEXITCODE) { throw 'Credential provisioning failed' }
    Producer -e "DEMO_ENDPOINT=$api/logs" -e "DEMO_APPLICATION=$appName" -e DEMO_EVENTS=1 $DemoImage run
    $rows = (Read-Api "logs?application=$appName&event=PAYMENT_PROCESSED").items
    if ($rows.Count -ne 1 -or $rows[0].sequenceNo -ne 1) { throw 'Expected one committed payment' }
    $record = Read-Api "logs/$($rows[0].id)"
    $payload = ($record.canonicalText | ConvertFrom-Json).payload
    if (!$payload.synthetic -or $payload.amount -ne 50000) { throw 'Unexpected signed payload' }
    $job = Post 'verification/jobs' @{streamId=$stream.id;kind='FULL'}
    $deadline = [datetime]::UtcNow.AddMinutes(3)
    do {
        $result = (Read-Api "verification/jobs/$($job.id)").result
        if ($result) { break }
        Start-Sleep -Seconds 2
    } while ([datetime]::UtcNow -lt $deadline)
    if ($result.outcome -ne 'VERIFIED' -or $result.checkedCount -ne 1) { throw 'Historical verification did not pass' }
    $point = (Read-Api "logs/$($record.id)/verification").checkpoints[0]
    if (!$point.objectVersion -or $point.digest -ne $result.checkpointDigest) { throw 'Missing retained checkpoint' }
    $object = @('--bucket',$Bucket,'--key',$point.objectKey,'--version-id',$point.objectVersion,'--region',$Region,'--no-cli-pager')
    & aws s3api get-object @object $file | Out-Null
    if ($LASTEXITCODE -or (Get-FileHash $file).Hash.ToLowerInvariant() -ne $point.digest) { throw 'S3 version digest mismatch' }
    $retention = & aws s3api get-object-retention @object --output json
    if ($LASTEXITCODE) { throw 'Could not read S3 retention' }
    $rule = ($retention | ConvertFrom-Json).Retention
    if ($rule.Mode -ne 'GOVERNANCE' -or [datetimeoffset]$rule.RetainUntilDate -le [datetimeoffset]::UtcNow) { throw 'Missing effective governance retention' }
    [pscustomobject]@{application=$appName;record=$record.id;job=$job.id;digest=$point.digest;version=$point.objectVersion;retainUntil=$rule.RetainUntilDate}
} finally {
    try {
        if ($issued) { Post "$path/credentials/$($issued.id)/revoke" @{} | Out-Null }
    } finally {
        & docker volume rm $volume 2>$null | Out-Null
        if (Test-Path -LiteralPath $file) { Remove-Item -LiteralPath $file }
    }
}
