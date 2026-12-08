[CmdletBinding()]
param([Parameter(Mandatory)][string]$Tag)
$ErrorActionPreference = 'Stop'
function Invoke-Docker {
    & docker @args
    if ($LASTEXITCODE) { throw "Docker fixture failed during $($args[0])" }
}
$dir = (Resolve-Path (Join-Path $PSScriptRoot '..')).Path
$prefix = 'ledgerlog-p10-' + [guid]::NewGuid().ToString('N').Substring(0,12)
$net = "$prefix-net"
$vol = "$prefix-cert"
$api = "$prefix-api"
$web = "$prefix-web"
Invoke-Docker run --rm --network none --mount "type=bind,source=$dir,target=/fixture,readonly" --entrypoint sh postgres:17.9-bookworm /fixture/checks/postgres.sh
try {
    Invoke-Docker network create --internal $net | Out-Null
    Invoke-Docker volume create $vol | Out-Null
    Invoke-Docker run --rm --network none -v "${vol}:/tls" --entrypoint sh postgres:17.9-bookworm -ec 'openssl req -x509 -nodes -newkey rsa:2048 -days 1 -subj /CN=localhost -addext subjectAltName=DNS:localhost -keyout /tls/privkey.pem -out /tls/fullchain.pem 2>/dev/null && chmod 0444 /tls/fullchain.pem && chown 101 /tls/privkey.pem'
    # The stand-in has one public file at the same health path as the API.
    Invoke-Docker run -d --name $api --network $net --network-alias api --entrypoint sh busybox:1.37.0 -ec 'mkdir -p /tmp/web/api/v1 && echo UP >/tmp/web/api/v1/health && exec httpd -f -p 8080 -h /tmp/web' | Out-Null
    Invoke-Docker run -d --name $web --network $net -v "${vol}:/run/tls:ro" --mount "type=bind,source=$dir/https.conf,target=/etc/nginx/conf.d/default.conf,readonly" "ledgerlog-frontend:$Tag" | Out-Null
    Invoke-Docker exec $web nginx -t
    $probe = @('run','--rm','--network',"container:$web",'-v',"${vol}:/run/tls:ro",'--entrypoint','curl',"ledgerlog-backend:$Tag",'-fsS','--retry','5','--retry-connrefused','--cacert','/run/tls/fullchain.pem')
    if ((Invoke-Docker @probe 'https://localhost:8443/api/v1/health') -ne 'UP') { throw 'HTTPS proxy did not reach the upstream' }
    if (((Invoke-Docker @probe 'https://localhost:8443/') -join '') -notmatch 'id="root"') { throw 'Console was not served over TLS' }
    Write-Host 'PASS trusted HTTPS handshake, console and proxied health'
} finally {
    & docker rm -f $web $api 2>$null | Out-Null
    & docker network rm $net 2>$null | Out-Null
    & docker volume rm $vol 2>$null | Out-Null
}
