#!/bin/sh
# Disposable postgres:17.9-bookworm container. Keep every identity inside this fixture.
set -eu
umask 077
install -d /etc/ledgerlog/owner /etc/ledgerlog/ca
openssl rand -hex 32 > /tmp/master
tr -d '\n' < /tmp/master > /etc/ledgerlog/owner/spring.datasource.password
chown postgres:postgres /tmp/master
openssl req -x509 -nodes -newkey rsa:2048 -days 1 -subj /CN=localhost \
    -addext subjectAltName=DNS:localhost -keyout /tmp/server.key -out /tmp/server.crt 2>/dev/null
cp /tmp/server.crt /etc/ledgerlog/ca/rds.pem
chown postgres:postgres /tmp/server.key /tmp/server.crt
gosu postgres initdb -D /tmp/db -U ledgerlog_owner --pwfile=/tmp/master \
    --auth-local=trust --auth-host=scram-sha-256 >/dev/null
gosu postgres pg_ctl -D /tmp/db -l /tmp/pg.log \
    -o '-k /tmp -c ssl=on -c ssl_cert_file=/tmp/server.crt -c ssl_key_file=/tmp/server.key' -w start
createdb -h /tmp -U ledgerlog_owner ledgerlog
DB_HOST=localhost sh /fixture/prepare-host.sh
DB_HOST=localhost sh /fixture/prepare-host.sh
if PGHOST=wrong-host PGHOSTADDR=127.0.0.1 PGSSLMODE=verify-full PGSSLROOTCERT=/etc/ledgerlog/ca/rds.pem \
    psql -X -w -U ledgerlog_app -d ledgerlog -c 'select 1' 2>/tmp/wrong-host; then exit 1; fi
grep -qi 'does not match host name' /tmp/wrong-host
echo 'PASS role bootstrap, repeat initialization, verified TLS and rejected hostname mismatch'
