#!/bin/sh
# Test-only supervisor. The runner can interrupt this worker through a private volume.
set -u
stop() {
    kill -TERM "$child" 2>/dev/null || :
    wait "$child" || :
    exit 0
}
while :; do
    java -jar /app/app.jar &
    child=$!
    interrupted=false
    trap stop TERM INT
    while kill -0 "$child" 2>/dev/null; do
        marker=/run/test-control/interrupt
        if [ -f "$marker" ] && [ "$(cat "$marker")" = interrupt ]; then
            kill -KILL "$child" || exit 1
            wait "$child" 2>/dev/null || :
            interrupted=true
            printf 'terminated\n' > "$marker" || exit 1
            break
        fi
        sleep 0.2
    done
    if [ "$interrupted" = false ]; then
        wait "$child"
        exit $?
    fi
done
