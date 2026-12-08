[CmdletBinding()]
param(
    [Parameter(Mandatory)][ValidatePattern('^[a-zA-Z0-9_][a-zA-Z0-9_.-]{0,127}$')][string]$Tag,
    [Parameter(Mandatory)][string]$OutputDirectory
)
$ErrorActionPreference = 'Stop'
function Invoke-Docker {
    & docker @args
    if ($LASTEXITCODE -ne 0) { throw "Docker failed during $($args[0])" }
}
$root = (Resolve-Path (Join-Path $PSScriptRoot '../..')).Path
$out = New-Item -ItemType Directory -Path $OutputDirectory
$names = foreach ($component in 'backend','frontend') {
    $name = "ledgerlog-${component}:$Tag"
    Invoke-Docker build --platform linux/amd64 --file "$root/$component/Dockerfile" --tag $name $root | Out-Host
    if ((Invoke-Docker image inspect --format '{{.Os}}/{{.Architecture}}' $name) -ne 'linux/amd64') {
        throw "Image platform mismatch for $name"
    }
    $name
}
$archive = Join-Path $out.FullName 'images.tar'
Invoke-Docker image save -o $archive @names
$identities = foreach ($name in $names) {
    $id = Invoke-Docker image inspect --format '{{.Id}}' $name
    "$name $id"
}
[IO.File]::WriteAllText((Join-Path $out.FullName 'image-ids.txt'), ($identities -join "`n") + "`n")
$sha = (Get-FileHash $archive -Algorithm SHA256).Hash.ToLowerInvariant()
[IO.File]::WriteAllText((Join-Path $out.FullName 'SHA256SUMS'), "$sha  images.tar`n")
Write-Host "Saved $archive with SHA-256 $sha"
