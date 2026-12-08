# Running the benchmarks

Run the opt-in benchmark from the `project/` folder with PowerShell 7 and Docker Compose using Linux containers. Allow space for the PostgreSQL heap and indexes, temporary WAL, Flight Recorder data and images. The two sustained runs alone take 20 minutes.

```powershell
./benchmarks/run.ps1
```

The script assigns a new `ledgerlog-bench-*` project and report directory under `test-results`. The benchmark overlay uses the isolated services in `compose.test.yaml` and publishes no ports. All application requests go through the benchmark frontend. The fixture generator, k6 and profiling tools run in containers. The regular Maven and Docker correctness suites run separately.

Compose limits each API and worker JVM to 512 MiB, PostgreSQL to 384 MiB, MinIO to 512 MiB and Nginx to 192 MiB. The services share the CPUs assigned to the Docker engine. The records include repeated ASCII padding, which matters when interpreting storage figures. The production authentication, signature checks, indexes, triggers and checkpoint publication remain active throughout the measurements.

## What is measured

- **Signed corpus.** Node derives an Ed25519 key from the fixed public fixture seed, uses deterministic UUIDs, timestamps and payloads, and signs the canonical record bytes. The first 100,000 rows belong to the history stream. The next 100 streams contribute 9,000 each in numeric order. The manifest records a SHA-256 digest of newline-delimited signed wire records at exactly 10,000, 100,000 and 1,000,000. PostgreSQL COPY preloads the search and verification corpus. A separate streaming pass reads the stored bytes and signatures, verifies all million records, checks every persisted head and reproduces the three digests.
- **Sustained writes.** For ten minutes per configuration, four k6 clients own one stream each. Two send individual records and two send batches of 32. A separate container signs the next contiguous range. Each client checks the committed receipt before advancing. The report includes per-mode accepted records per wall-clock second and request latency at P50, P95 and P99. Singles and batches share the same API instance.
- **Burst.** One hundred k6 clients prepare independent eight-record batches, then release them at a common start time. The report includes retryable HTTP errors as well as completed streams. The harness compares receipt totals with PostgreSQL rows and stream heads for each write scenario. `burst_completion_ms` measures time through any retries.
- **Indexed search.** Four authenticated clients issue 120 requests, split equally among ordered browsing, full-text search and JSON containment. Each must return 25 rows from the corpus. The plan files record actual rows, execution times, buffers and chosen indexes using the explorer's joined projection and predicates.
- **Verification and recovery.** Each configuration queues a full scan of the 100,000-record history stream and checks the result, checked count and checkpoint digest. A separate run interrupts the worker after reported progress, waits for its replacement and measures time to the second attempt's verified result. The automatic scheduler uses a one-day polling interval to keep periodic jobs out of timed ingestion.
- **Paired configurations.** Pass A uses the driver's ordinary batch handling. Pass B enables PostgreSQL JDBC `reWriteBatchedInserts`. The batch size, four-connection Hikari pool, images, million-row starting corpus, client counts, record shape and service limits stay the same. The API restarts for each configuration. Fresh write streams keep both passes measuring new records. Pass B follows A on the same database, so cache warmth and database growth can affect the comparison.
- **Profiling.** Java Flight Recorder samples execution and thread parking during each sustained run. Stack categories can overlap. PostgreSQL records normalized statement calls, rows and execution time. Periodic samples capture active API connections, database lock waiters and per-container CPU and memory. Samples can miss short peaks. Table-and-index bytes per record exclude WAL, MinIO and container image layers.

Open `measurements.md` in the printed results directory for latency, throughput, storage, recovery and resource tables. The directory also contains machine information, original k6 summaries, query plans, SQL and JVM profiles, sampled resources and the corpus manifest and audit.

For a search-only comparison on a preserved project, keep the corpus and JDBC configuration fixed and stop its benchmark worker. Run a warm-up and a measured workload with the original API image before rebuilding the benchmark API. Repeat both runs on the revised image. The optional `RESULT_PREFIX` gives each k6 run its own file. To measure the revised image, append the following arguments to the project's `docker compose` options.

```sh
run --rm --no-deps k6 run --quiet -e LABEL=b -e MODE=search -e RESULT_PREFIX=revised-measured /bench/workload.js
```

Run `exec -T fixtures node /bench/observe.mjs plans revised` with the same Compose options to compare both browsing plans and verify equality of the ordered browse, text and payload results in PostgreSQL. Keep the initial warm-up results when reporting cold-start errors.

The profiler reads the saved recording in a separate container after the timed workload. If report processing is interrupted, rerun the script with `-Project` and `-Reports` set to the original values and add `-Resume`. It reuses completed k6 results. Start a fresh project if a writer stopped mid-scenario before it produced a complete result.

If the benchmark containers were stopped, start the existing data services, API, frontend and fixtures before resuming. Keep the original API image for any outstanding baseline comparison. For an interrupted recovery measurement, inspect the saved queue before starting the worker and time a fresh job on the same history stream.

## Cleanup

After saving the reports, substitute the **printed benchmark project name** for the example below. This removes that project's temporary data, credentials and containers.

```sh
docker compose -p ledgerlog-bench-EXAMPLE -f compose.test.yaml -f benchmarks/compose.yaml down -v
```

