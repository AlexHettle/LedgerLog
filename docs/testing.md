# Run the local test suite

From the `project/` folder, use Docker with Linux containers and Docker Compose. The first build downloads the pinned Java, Node and Chromium dependencies. Test execution uses the project's internal network.

```sh
docker compose -p ledgerlog-test -f compose.test.yaml run --build --rm test-suite
```

Compose starts the isolated data services, waits for Flyway and storage initialization to succeed, and checks API, worker and frontend readiness. The runner executes every required group, continues gathering results after a group failure, and returns zero only after all checks pass.

| Group | Evidence |
| --- | --- |
| Backend and libraries | Spring/JUnit, SHA-256, Ed25519, canonicalization, protocol vectors, durable SQLite queue and SDK retries |
| PostgreSQL contract | Fresh database per run. Exercises authorization, duplicate and concurrent ingestion, logical ordering, checkpointed truncation, projection changes and SQL search plans |
| Running stack | Registration and signed ingestion through Nginx, retained MinIO versions, pinned signatures and the committed head |
| Process recovery | Checks Flyway's applied scripts against the packaged migrations. Kills the demo JVM after two SQLite commits, restarts it on the same queue, and replays the original bytes. Interrupts the worker JVM with a leased job, observes the unfinalized lease, and verifies completion on attempt two. Truncates that fixture's tail and checks the protected checkpoint detects it |
| Frontend and browser | TypeScript, ESLint, Vitest, production build, Nginx smoke checks and a Chromium session covering registration, live updates, paging, verification and investigation |
| Branch coverage | JaCoCo XML and HTML for the backend and all three libraries. A 90% minimum applies separately to crypto-core, protocol, and the combined historical scanner, checkpoint archive and verification finalizer. SDK coverage is reported alongside its behavioral contracts |

## Inspect a result

The terminal prints the run-specific path under `../test-results/suite-*/`. Open `summary.txt` for counts, elapsed time, missing cases, failing case names and branch coverage. Each group has a log. Java, frontend, browser and smoke checks emit JUnit XML. Open `browser/html/index.html` for the Playwright report. A failed browser test retains an action trace with timings and source locations. The exported trace omits action arguments, HTTP traffic and page contents that can carry credentials.

The runner checks actual JUnit case names against `tests/runner/required-tests.json`, including the common verification contract inherited by the PostgreSQL suite. Keep that inventory in sync when changing a required test or parameterized vector. Unexpected skips, missing evidence and a failing subprocess all fail the run.

If Compose exits before printing a report path, inspect startup first.

```sh
docker compose -p ledgerlog-test -f compose.test.yaml ps -a
docker compose -p ledgerlog-test -f compose.test.yaml logs migrate storage-init postgres worker
```

## Repeat and clean up

Run the same public command again for a warm rerun. Each run gets a new report directory, contract database, and scoped account and organization for live API and browser fixtures. The corresponding registry and checkpoint objects have unique scope prefixes. Locks reject simultaneous runs that share either a test project or a report directory. The test worker's private control volume lets the suite interrupt only that worker process.

For a completely fresh run, remove the disposable **test project** and its named volumes, then invoke the public command again. The bind-mounted report directory survives cleanup.

```sh
docker compose -p ledgerlog-test -f compose.test.yaml down -v
docker compose -p ledgerlog-test -f compose.test.yaml run --build --rm test-suite
```

## Verify failure propagation

The first command below deliberately fails smoke and browser assertions. The second points the isolated migration process at an unavailable local database port. Each command should return nonzero. Rerun the public command without the override to restore normal test configuration.

```sh
docker compose -p ledgerlog-test -f compose.test.yaml run --build --rm -e LEDGERLOG_FORCE_FAILURE=1 test-suite
docker compose -p ledgerlog-test -f compose.test.yaml -f tests/compose.init-failure.yaml run --rm test-suite
```

To check the missing-test gate on a healthy test stack, run this command from PowerShell or a POSIX shell. It omits the two foundation health tests only inside the disposable runner container. The backend test process can succeed with the remaining cases, and the suite must still exit nonzero and name both missing cases.

```sh
docker compose -p ledgerlog-test -f compose.test.yaml run --rm --no-deps --entrypoint sh test-suite -ec 'mv /suite/backend/src/test/java/io/ledgerlog/FoundationHealthTest.java /tmp/ && exec python3 -u /suite/report.py'
```

The separate host-side container restart fixtures remain available for testing Docker container replacement. The default suite exercises abrupt child-process termination with persisted PostgreSQL, MinIO and SDK state. [Additional Docker lifecycle checks](console.md)

### Release dependency checks

Run `npm audit` and `npm audit --omit=dev` from `project/frontend/` to check the lockfile against current advisories. The production console serves static assets through Nginx. Vite and Vitest run during development, builds and tests.

The backend pins embedded Tomcat 10.1.62. The outstanding cluster TLS-PSK advisory (CVE-2026-133325) concerns clustered Tomcat nodes. LedgerLog configures standalone embedded servers and uses Nginx for HTTPS termination. Reassess that advisory before enabling Tomcat clustering. [Apache Tomcat security advisories](https://tomcat.apache.org/security-10.html)
