$ErrorActionPreference = 'Stop'
$root = (Resolve-Path "$PSScriptRoot/../../..").Path
$compiler = Join-Path $env:WINDIR 'Microsoft.NET/Framework/v4.0.30319/csc.exe'
$source = Join-Path $PSScriptRoot 'Launcher.cs'
foreach ($name in 'Build LedgerLog', 'Run LedgerLog', 'Test LedgerLog') {
    $output = Join-Path $root "$name.exe"
    $options = @('/nologo', '/optimize+', '/target:exe', '/platform:anycpu', "/out:$output")
    if ($name -eq 'Build LedgerLog') { $options += '/define:BUILD' }
    if ($name -eq 'Run LedgerLog') { $options += '/define:RUN' }
    & $compiler @options $source
    if ($LASTEXITCODE -ne 0) { throw "Could not compile $name.exe" }
}
