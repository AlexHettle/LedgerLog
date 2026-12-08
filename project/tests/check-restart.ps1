# Registration lifecycle check. The isolated Compose project keeps its volumes.
$ErrorActionPreference = 'Stop'
Push-Location (Split-Path $PSScriptRoot -Parent)
try {
    function Invoke-Stack {
        & docker compose -p ledgerlog-restart -f compose.test.yaml @args
        if ($LASTEXITCODE -ne 0) { throw "Restart check failed during Compose $($args[0])" }
    }

    function Read-InstallationId {
        $value = Invoke-Stack exec -T postgres psql -X -A -t -v ON_ERROR_STOP=1 -U ledgerlog_owner -d ledgerlog -c 'SELECT installation_id FROM foundation WHERE singleton'
        return [guid]::Parse(($value -join '').Trim())
    }

    function Read-Registration([guid]$applicationName) {
        $query = @"
select a.id, a.enabled, s.id, h.sequence_no, h.head_hash, k.manifest_digest,
       u.version_no, u.manifest_digest, c.id, c.revoked, coalesce(r.key_id,'')
from applications a join log_streams s on s.application_pk=a.id
join stream_heads h on h.stream_pk=s.id join producer_keys k on k.stream_pk=s.id
join registry_updates u on u.stream_pk=s.id
left join registry_key_ranges r on r.stream_pk=s.id and r.version_no=u.version_no
join credential_streams cs on cs.stream_pk=s.id join producer_credentials c on c.id=cs.credential_id
where a.organization_id='local' and a.application_id='$applicationName' order by u.version_no
"@
        $rows = @(Invoke-Stack exec -T postgres psql -X -A -t -v ON_ERROR_STOP=1 -U ledgerlog_owner -d ledgerlog -c $query)
        if ($rows.Count -ne 2) { throw 'Expected two retained registration updates' }
        return $rows
    }

    $marker = [guid]::NewGuid().ToString()
    $objectClient = 'mc alias set fixture http://minio:9000 ledgerlog-owner "$(cat /run/owner/password)" >/dev/null'
    Invoke-Stack up --build -d --wait frontend worker
    $before = Read-InstallationId
    Invoke-Stack run --build --rm --no-deps -e "LEDGERLOG_RESTART_APP=$marker" --entrypoint mvn test-suite -o -B -ntp -f /suite/backend/pom.xml '-Dtest=RegistrationStackIT' test
    $registration = @(Read-Registration $marker)
    Invoke-Stack run --rm --no-deps --entrypoint /bin/sh storage-init -ec "$objectClient; echo $marker | mc pipe fixture/ledgerlog-trust/restart-$marker >/dev/null"
    Invoke-Stack down
    Invoke-Stack up -d --wait frontend worker
    if ((Read-InstallationId) -ne $before) { throw 'PostgreSQL installation ID changed after recreation' }
    if (Compare-Object $registration @(Read-Registration $marker)) { throw 'Registration metadata changed after recreation' }
    $segment = [Convert]::ToBase64String([Text.Encoding]::UTF8.GetBytes($marker)).TrimEnd('=').Replace('+','-').Replace('/','_')
    $objectKey = "registry/bG9jYWw/$segment/cGF5bWVudHM/3.json"
    $digest = Invoke-Stack run --rm --no-deps --entrypoint /bin/sh storage-init -ec "$objectClient; mc cat fixture/ledgerlog-trust/$objectKey | sha256sum"
    if ((($digest -join '').Trim() -split '\s+')[0] -ne ($registration[-1] -split '\|')[7]) {
        throw 'Retained registry bytes disagree with the pre-restart publication'
    }
    $value = Invoke-Stack run --rm --no-deps --entrypoint /bin/sh storage-init -ec "$objectClient; mc cat fixture/ledgerlog-trust/restart-$marker"
    if (($value -join '').Trim() -ne $marker) { throw 'MinIO marker did not survive recreation' }
    Write-Output 'PASS PostgreSQL registration metadata, revoked credentials and signed MinIO registry survived recreation.'
} finally {
    Pop-Location
}
