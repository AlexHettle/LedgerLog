[CmdletBinding()]
param(
    [Parameter(Mandatory)][string]$Organization,
    [Parameter(Mandatory)][string]$Application,
    [Parameter(Mandatory)][string]$Stream,
    [Parameter(Mandatory)][ValidateRange(1,9007199254740991)][long]$FirstSequence,
    [Parameter(Mandatory)][string]$Destination
)
$ErrorActionPreference='Stop'
function Encode-Id([string]$id) {
    [Convert]::ToBase64String([Text.Encoding]::UTF8.GetBytes($id)).TrimEnd('=').Replace('+','-').Replace('/','_')
}
function Read-PublicFile([string]$path) {
    $value = docker compose exec -T api cat $path
    if ($LASTEXITCODE) { throw "Cannot read the public evidence at $path" }
    return ($value -join "`n").Trim()
}
$encoded = ((Encode-Id $Organization),(Encode-Id $Application),(Encode-Id $Stream)) -join '/'
$scopeHash = [Convert]::ToHexString([Security.Cryptography.SHA256]::HashData([Text.Encoding]::ASCII.GetBytes($encoded))).ToLowerInvariant()
$keys = [ordered]@{
    registryKeyId='local-registry-1'; registryKey=(Read-PublicFile '/run/registry-root/registry.spki')
    checkpointKeyId='local-checkpoint-1'; checkpointKey=(Read-PublicFile '/run/registry-root/checkpoint.spki')
}
$receipt = Read-PublicFile "/run/archive-receipts/$scopeHash/$FirstSequence.json"
$check = $receipt | ConvertFrom-Json
if ($check.organizationId -cne $Organization -or $check.applicationId -cne $Application -or $check.streamId -cne $Stream -or $check.firstSequence -ne $FirstSequence) {
    throw 'Witness scope or first sequence differs from the requested segment'
}
$out = New-Item -ItemType Directory -Path $Destination
[IO.File]::WriteAllText((Join-Path $out.FullName 'trusted-keys.json'), ($keys | ConvertTo-Json))
[IO.File]::WriteAllText((Join-Path $out.FullName 'checkpoints.json'), $receipt)
Write-Host "Copied public pins and independent checkpoint evidence to $out"
