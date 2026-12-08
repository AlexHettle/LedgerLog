# Run after the browser group in the isolated Compose suite.
$ErrorActionPreference = 'Stop'
Push-Location (Split-Path $PSScriptRoot -Parent)
try {
    function Invoke-Stack {
        & docker compose -p ledgerlog-test -f compose.test.yaml @args
        if ($LASTEXITCODE -ne 0) { throw "Console persistence check failed during Compose $($args[0])" }
    }
    function Read-State([string]$query) {
        return @(Invoke-Stack exec -T postgres psql -XAt -v ON_ERROR_STOP=1 -U ledgerlog_owner -d ledgerlog -c $query)
    }
    $application = (Read-State @"
select a.id from applications a join verification_streams s on s.application_id=a.application_id and s.organization_id=a.organization_id
join integrity_violations v on v.scope_key=s.scope_key where a.application_id like 'browser-%' and v.status='ACKNOWLEDGED'
order by v.last_ms desc limit 1
"@)
    if (!$application) { throw 'Run the Docker browser suite to create a completed investigation first.' }
    $id = [guid]::Parse($application).ToString()
    $query = @"
with scope as (select s.scope_key from verification_streams s join applications a on a.organization_id=s.organization_id
and a.application_id=s.application_id where a.id='$id' and s.stream_id='orders')
select 'record',id::text,encode(canonical_bytes,'base64'),encode(signature,'hex'),record_hash from log_records where application_pk='$id'
union all select 'checkpoint',sequence_no::text,digest,object_key,object_version from integrity_checkpoints join scope using(scope_key)
union all select 'history',v.id::text,h.username,h.status,h.note from integrity_violations v join scope using(scope_key)
join violation_history h on h.violation_id=v.id
order by 1,2
"@
    $before = Read-State $query
    if (@($before -like 'record|*').Count -ne 3 -or !($before -like 'checkpoint|*') -or !($before -like 'history|*')) {
        throw 'Expected three signed records, a retained checkpoint and investigation history.'
    }
    Invoke-Stack stop frontend worker api postgres minio
    Invoke-Stack up --force-recreate -d --wait frontend worker
    $after = Read-State $query
    if (($before -join "`n") -cne ($after -join "`n")) { throw 'Console evidence changed across recreation.' }
    'PASS Three signed records, signatures, checkpoint references and investigation history survived recreation.'
} finally {
    Pop-Location
}
