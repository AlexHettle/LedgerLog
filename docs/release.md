# LedgerLog 0.1.0 · local release

## Portfolio summary

LedgerLog helps an operator answer “Does the payment record we can search today match what the application signed?” A Java producer signs and queues each event locally. The service indexes the event in PostgreSQL, and a separate worker compares the searchable record with its signature, its neighbors and independently retained checkpoints. The browser shows the evidence behind each finding.

The project includes a Java 21 SDK, a Spring Boot API and worker, PostgreSQL, MinIO and a React console. An independent audit checked one million signatures and 101 stream heads on the benchmark installation. The revised application-filtered browse query reached 43.2 ms warmed P95. Combined sustained ingestion reached 424.5 records/s against a 1,000 records/s goal. [Measurements and host](benchmarks.md)

## Walk through the payment investigation

Every payment in this walkthrough is synthetic. The SDK signs locally generated test data, including the amount and a random reference. The demo sends these records only to its own LedgerLog stack.

From the `project/` folder with Docker running and PowerShell 7 installed:

```powershell
pwsh -File demo/release.ps1
```

1. The walkthrough starts a fresh stack on a random loopback port, signs in as the local administrator and registers `payment-service / transactions`, a public key and a scoped producer credential.
2. Chromium opens a live explorer subscription before the Java SDK emits three events. The first is a signed USD 50,000 payment. The explorer displays its arrival without a page refresh.
3. A full scan verifies the three events and retains a checkpoint at sequence 3. The fixture changes only the searchable amount for sequence 1 to USD 5,000. The demo worker schedules full scans every 12 seconds. A subsequent scan opens a projection-mismatch finding.
4. The browser opens the record, checks the signed amount and inspects the indexed value and investigation. The fixture restores the amount and verifies the original boundary again.
5. The fixture removes sequence 3 and rewinds its head to 2. The surviving chain is internally consistent. A full scan reports a checkpoint mismatch at sequence 3 because the witness still remembers it.
6. Read `summary.json`, `live.png`, `signed.png` and `finding.png` in the printed results directory. The script stops and removes its own randomly named demo project and volumes on exit. It can be run again from a clean copy.

## Release checklist

| Requirement | Reproducible evidence |
| --- | --- |
| FR-01 · accounts and roles | Backend and PostgreSQL authorization contracts exercise organization scope, role and session protections. |
| FR-02 · registration | Registration contracts and browser scenarios create applications and streams, issue credentials, disable ingestion and exercise signing-key rotation and revocation. |
| FR-03 · durable Java SDK | SDK tests cover levels, ordered signatures and retries. The process recovery group restarts the producer on its SQLite queue. |
| FR-04 · signed ingestion | PostgreSQL contracts cover duplicate delivery, invalid signatures, concurrent writes and atomic batch rollback. |
| FR-05 · historical verification | Historical scanner checks signed bytes, projections, key ranges, chain and retained boundaries. |
| FR-06 · explorer | Browser tests cover filtered searches, stable paging, evidence details and live reconnect. |
| FR-07 · investigations | Browser and API contracts exercise persistent findings, acknowledgments, notes and history. |
| FR-08 · worker jobs | Scheduler and process recovery checks cover scan windows, manual jobs, cancellation, lease expiry and retry. |
| FR-09 · checkpoints | MinIO and witness checks exercise retained versions, signed boundaries and detection of a rewound tail. |
| FR-10 · analytics | Console contracts cover ingestion, integrity and storage metrics and observed scope. |
| FR-11 · runnable producer and fixture | The payment walkthrough drives the real SDK and Chromium against an isolated stack. |
| FR-14 · mandatory local suite | The README gives the exact Compose command. The runner checks required test identities, coverage, missing cases and process exit status. |

The shareable directory contains source, lockfiles, public protocol vectors, diagrams, reviewed screenshots and benchmark measurements. Runtime volumes, private keys, issued credentials, raw test output and dependency caches stay on the machine. To reproduce the directory, run `python project/tools/package_release.py` from the repository root with Python 3.9 or later. The packager requires a new destination and writes SHA-256 sums to `docs/SHA256SUMS`. [Local setup and tests](../README.md)

## GitHub release download

Push a version tag matching the Maven project version (for example, `v0.1.0`) on the commit you intend to release. After both CI jobs pass, GitHub Actions packages that tag from the reviewed file inventory, checks its SHA-256 manifest, and attaches the ZIP to a draft GitHub release for review and publication. The generated `releases/` directory stays local.
