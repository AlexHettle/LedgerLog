# Event console

Open the [local console](http://127.0.0.1:8080) and sign in using the bootstrap account from the [registration guide](api/admin-registration.md). The organization selector lists the memberships of the signed-in account. Viewers can search records and inspect evidence, findings and jobs. Operators can also run or cancel scans and update investigations. Administrators manage applications, streams, signing keys, bearer credentials and scan intervals.

## Follow a signed event

1. Under **Applications**, register the application's external ID, add a stream, and register its Ed25519 public key. Issue a credential for that stream and copy its one-time token. The Java SDK example uses the selected scope and key.
2. Open **Log explorer** and filter by application. **Filters** adds the stream, event, JSON containment, observation, source-time range and page size. Search text matches event and indexed payload terms. Dates use an inclusive start and exclusive end. **Next** continues after the last source timestamp and UUID.
3. Open an event to see the signed fields, exact canonical bytes, indexed payload and up to two adjacent records on either side. Compare the key, signature, predecessor hash, covering checkpoint and scan history. A verified observation identifies the sequence range and completion time of that scan. Records beyond its boundary need another scan.
4. Use **Verification jobs** to queue a full or incremental scan. The job detail shows progress, attempts, result and scope. In **Integrity center**, open a finding to inspect the earliest affected sequence, update its investigation status and notes, or verify the affected stream. Investigation history and technical clearance are tracked separately.
5. **Pause live updates** freezes automatic event-driven refresh. Resume or reconnect to read the latest REST state. PostgreSQL commits trigger organization-specific refresh hints for records, verification jobs and findings. The stream coalesces bursts and carries no signed records or credentials.

## Acceptance checks

From `project/`, run the isolated stack with `docker compose -p ledgerlog-test -f compose.test.yaml run --build --rm test-suite`. The Chromium workflow uses a fresh producer and real Ed25519 signatures. Its JUnit report and a dashboard screenshot are saved under the run's `browser` directory. Then run `.\tests\check-console-restart.ps1` to recreate that stack and compare its signed records, checkpoint references and investigation history across the restart.

The PostgreSQL contract builds a disposable 12,000-row search fixture and records `EXPLAIN (ANALYZE, BUFFERS)` for sorted browsing, text search and JSON containment. The test checks the indexes selected with normal planner settings. The plans and timings appear in `registration-postgres.log`. These measurements describe the fixture on the machine running the suite. [Search, analytics and live API](api/explorer.openapi.yaml)
