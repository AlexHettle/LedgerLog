# Historical integrity verification

The worker verifies one organization's application stream at a time. A completed job records what it observed, including its boundary, start and end times, number of records examined, first failure, and the registry and checkpoint digests available for that run. The operator endpoints use the same session, CSRF token and organization header as registration. [Verification OpenAPI](api/verification.openapi.yaml)

## Run and inspect a scan

1. Submit `POST /api/v1/verification/jobs` with the internal stream UUID and a scan kind, for example `{"streamId":"43aee549-c83a-4573-b87c-42498386b0d7","kind":"FULL"}`. The API returns HTTP 202 and a job ID.
2. Read `GET /api/v1/verification/jobs/{id}`. While the worker is running, `progressSeq` is its last reported sequence. After completion, `result` contains the inclusive range, counts, evidence and trust references. A job can complete with a failed integrity check. A job that exhausts its attempts ends in `FAILED` with an `INCONCLUSIVE` result.
3. Read `GET /api/v1/streams/{id}/integrity` for the scoped status and last scan. `NOT_VERIFIED` means there is no completed result. Outstanding findings take precedence in the stream summary. The last scan keeps its original outcome.
4. Read `GET /api/v1/violations` and `GET /api/v1/violations/{id}` for evidence, first and latest observation, count, technical clearance time and investigation history. Use `PATCH /api/v1/violations/{id}` with a status, note, or both. A subsequent successful full scan can clear the technical finding. Investigation notes and earlier failed results remain available.

Viewers can read within their organization. Operators and administrators can queue or cancel jobs and update investigations. Use `POST /api/v1/verification/jobs/{id}/cancel` to invalidate a pending, retrying or running attempt. Lists default to 100 items and accept a limit through 500. API times ending in `Ms` are Unix epoch milliseconds. The job list includes external stream names, while job creation and the stream integrity route take the internal stream UUID.

## What the worker verifies

A read-only repeatable-read transaction captures the head and reads the stream in sequence order using bounded pages. Concurrent ingestion can append beyond the captured boundary. The worker recomputes the SHA-256 hash of the exact canonical evidence, validates the Ed25519 signature against the signed registry and authorized sequence range, checks predecessor links, and compares scope, record ID, sequence, producer timestamp, level, event, payload, key ID and predecessor with stored projections. The server supplies the ingestion timestamp. Historically authorized signatures from a subsequently revoked key can verify and contribute to `revokedCount`.

A full scan starts at sequence 1 and checks all retained checkpoint boundaries. An incremental scan starts at the latest witnessed checkpoint, rechecks that record and covers the tail. Both include the anchor in their checked count when one is present. An empty registered stream has zero checked records, a boundary of zero and no record checkpoint. A gap reports the first missing sequence. Rewinding the database head behind a retained checkpoint reports a checkpoint mismatch even if the surviving rows form a valid chain.

The scheduler defaults to five-minute incremental windows and daily full windows. It discovers streams from registration, previously scheduled scopes, protected object listings and a separate witness volume. A change at the active boundary or in new records can be observed in the next incremental window. Damage earlier than the anchor can require the next full scan. Allow additional time for the scheduler tick, queueing, verification and retries. A manual full job can revisit that range sooner. Deletion of a suffix first accepted after the newest independently retained boundary can evade detection if both the rows and head are rolled back. Events that never reached the ledger have no verification evidence.

## Checkpoint and worker recovery

The worker has its own Ed25519 checkpoint identity and a read-only registry public pin. The API has the registry signer. Registration rejects producer keys matching either control key. Local MinIO stores versioned checkpoint objects under the encoded stream scope, sequence and signed digest. A separate witness volume records the expected scopes, observed registry references, exact publication plans and retained object versions. Keep the database, object storage, identity, pin and witness volumes together across restarts. The local deployment assumes administrators maintain those protected volumes. Configure cloud retention and Object Lock when deploying to S3.

A worker verifies the prior boundary and the registry before signing a new checkpoint. It records the intended bytes, conditionally creates the object, reads the retained version back, records the version in the witness, and then commits the SQL reference and job result. After an interrupted upload the next valid attempt reconciles the same signed bytes. A missing expected version, ambiguous listing, registry mismatch or unavailable trust store prevents a new checkpoint. Only a successful full scan can resume publication after an unresolved finding.

PostgreSQL claims work with `FOR UPDATE SKIP LOCKED`. Each attempt has an owner, a fresh token and a renewable lease. Recovery, cancellation and shutdown invalidate previous authority to publish a result. Each worker runs one scan at a time. Defaults are configurable through Spring properties.

| Property | Default | Purpose |
| --- | --- | --- |
| `verification.incremental-ms` / `verification.full-ms` | 300000 / 86400000 | Schedule windows |
| `verification.scheduler-ms` / `verification.poll-ms` | 15000 / 1000 | Discovery and job polling |
| `verification.lease-seconds` / `verification.renew-ms` | 60 / 15000 | Attempt ownership and renewal |
| `verification.max-attempts` | 5 | Attempt limit with exponential retry backoff |
| `verification.batch-size` / `verification.snapshot-seconds` | 128 / 300 | Records per page and snapshot timeout |

Choose a renewal interval shorter than the lease. A snapshot holds a database connection and can retain old PostgreSQL row versions until it finishes. Page size bounds record memory. Larger histories and object-store latency can require tuning the snapshot timeout and worker capacity.

## Acceptance evidence

The native Maven contract submits real signed records over HTTP, scans H2 with an in-memory versioned object fixture and a separate filesystem witness, and mutates only its synthetic test data. One full scan covers sequences 1–2, followed by an incremental scan of 2–3 after an append and key revocation. Another fixture appends sequence 2 after a scan captures sequence 1. The first result stays bounded at 1 and the next scan reaches 2. The scheduler fixture records elapsed milliseconds from a synthetic projection change to its observation in the Surefire report. It invokes the scheduling tick directly, so this timing excludes the ordinary wait for the next window.

The Compose suite passed the same contract on disposable PostgreSQL and checked the worker's checkpoint against an independently read MinIO version and public pin. In the dedicated `ledgerlog-worker-test` project, the restart check interrupted a live worker after claim. After lease expiry the replacement verified both records on attempt two and retained one checkpoint at sequence two. [Worker restart check](../project/tests/check-worker-restart.ps1)
