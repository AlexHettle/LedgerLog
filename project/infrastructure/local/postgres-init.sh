#!/bin/sh
# The postgres entrypoint runs this once when initializing a new data volume.
(
    set -eu
    export LEDGERLOG_APP_PASSWORD="$(cat /run/db/spring.datasource.password)"
    psql -v ON_ERROR_STOP=1 --username "$POSTGRES_USER" --dbname "$POSTGRES_DB" <<'SQL'
\getenv app_password LEDGERLOG_APP_PASSWORD
CREATE ROLE ledgerlog_app LOGIN PASSWORD :'app_password';
SQL
)
