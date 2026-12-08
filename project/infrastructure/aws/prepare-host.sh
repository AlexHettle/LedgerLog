#!/bin/sh
# First boot or a repeat on the same installation. Run as root on the deployment host.
set -eu
umask 077
: "${DB_HOST:?Supply the exact Terraform db_host output}"
base=/etc/ledgerlog
state=/var/lib/ledgerlog
owner=$base/owner/spring.datasource.password
test -s "$owner"
test -s "$base/ca/rds.pem"
for dir in owner runtime bootstrap; do
    install -d -o 10001 -g 10001 -m 0700 "$base/$dir"
done
chown 10001:10001 "$owner"
chmod 0400 "$owner"
for dir in registry checkpoint pins witness; do
    install -d -o 10001 -g 10001 -m 0700 "$state/$dir"
done
# Install only complete secrets and retain existing values on retries.
for file in "$base/runtime/spring.datasource.password" "$base/bootstrap/bootstrap.password"; do
    if [ ! -e "$file" ]; then
        tmp=$(mktemp "$file.XXXXXX")
        secret=$(openssl rand -hex 32)
        printf '%s' "$secret" > "$tmp"
        unset secret
        chown 10001:10001 "$tmp"
        chmod 0400 "$tmp"
        ln "$tmp" "$file" || { rm -f "$tmp"; exit 1; }
        rm -f "$tmp"
    fi
    test -s "$file"
done
export PGHOST="$DB_HOST" PGDATABASE=ledgerlog PGSSLMODE=verify-full PGSSLROOTCERT="$base/ca/rds.pem"
PGPASSWORD=$(cat "$owner")
APP_DB_PASSWORD=$(cat "$base/runtime/spring.datasource.password")
export PGPASSWORD APP_DB_PASSWORD
psql -X -v ON_ERROR_STOP=1 -U ledgerlog_owner <<'SQL'
\getenv app_password APP_DB_PASSWORD
SELECT format('CREATE ROLE ledgerlog_app LOGIN PASSWORD %L', :'app_password')
WHERE NOT EXISTS (SELECT FROM pg_roles WHERE rolname = 'ledgerlog_app') \gexec
SQL
export PGPASSWORD="$APP_DB_PASSWORD"
unset APP_DB_PASSWORD
test "$(psql -XAt -v ON_ERROR_STOP=1 -U ledgerlog_app -c 'SELECT ssl FROM pg_stat_ssl WHERE pid = pg_backend_pid()')" = t
echo "Verified TLS and runtime database login."
