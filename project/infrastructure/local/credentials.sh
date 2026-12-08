#!/bin/sh
set -eu
umask 077
# Each consumer mounts only its own credential volumes. Rename after writing
# so interruption cannot leave a partially initialized password in place.
generate() {
    file=$1
    if [ ! -s "$file" ]; then
        head -c 32 /dev/urandom | od -An -tx1 | tr -d ' \n' > "$file.tmp"
        [ "$(wc -c < "$file.tmp")" -eq 64 ]
        chmod 0444 "$file.tmp"
        mv "$file.tmp" "$file"
    fi
}
generate /secrets/db-owner/spring.datasource.password
generate /secrets/db-runtime/spring.datasource.password
generate /secrets/s3-owner/password
generate /secrets/s3-runtime/storage.secret-key
generate /secrets/s3-registration/storage.secret-key
generate /secrets/s3-worker/storage.secret-key
chown 10001:10001 /secrets/checkpoint /secrets/witness
chown 10001:10001 /secrets/archive-witness
chmod 0700 /secrets/archive-witness
chmod 0700 /secrets/checkpoint /secrets/witness
generate /secrets/bootstrap/bootstrap.password
chown 10001:10001 /secrets/registry
chmod 0700 /secrets/registry
chown 10001:10001 /secrets/registry-root
chmod 0700 /secrets/registry-root
