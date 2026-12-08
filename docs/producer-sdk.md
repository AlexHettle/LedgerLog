# Produce and ingest signed events

## Java producer

From `project/`, build the independent SDK with Java 21 and `mvn -f libraries/pom.xml install`. Add `io.ledgerlog:producer-sdk:0.1.0` to the producer's dependencies. Register the application's external IDs, public signing key and scoped bearer credential. Supply the producer-owned Ed25519 private key through the signing provider. [Registration guide](api/admin-registration.md)

```java
var config = new ProducerConfig(
    URI.create("http://127.0.0.1:8080/api/v1/logs"),
    new StreamScope("local", "payment-service", "transactions"),
    "payment-key-01", (purpose, scope, id) -> privateKey,
    token, Path.of("producer-state", "transactions.sqlite"),
    10_000, Duration.ofSeconds(10));

try (var logger = new ProducerLogger(config)) {
    UUID id = logger.info("PAYMENT_PROCESSED", Map.of("amount", 50000, "currency", "USD"));
    boolean acknowledged = logger.flush(Duration.ofSeconds(15));
}
```

`ProducerConfig` and `ProducerLogger` are in `io.ledgerlog.sdk`. `StreamScope` is in `io.ledgerlog.protocol`. Each of the six level methods returns the event UUID after SQLite commits the signed bytes, assigned sequence and hash. A single sender delivers pending entries oldest first. `flush` waits for server acknowledgments through the sequence assigned at entry. A timed-out flush or a process exit leaves unacknowledged bytes on disk. Reopen the same file and scope to continue. Allocate a separate stream and database for each concurrent sequencer and preserve the entire state directory and signing identity across restarts.

The queue applies backpressure by throwing `IllegalStateException` before assigning a sequence when full. `status()` exposes assigned, acknowledged and pending counts and the reason delivery halted. Network failures, timeouts, HTTP 408, 425, 429 and server errors retain the pending record and trigger retries with jitter. The retry delay grows to 30 seconds and respects a server retry delay up to five minutes. A permanent rejection or mismatched success receipt persists a halt. After investigating the stream head, key and credentials, call `resumeDelivery()` to retry the stored bytes. For planned key rotation, pause new logging, flush, close, activate the new public key and reopen the same database with the replacement signing provider.

## Ingestion API

The SDK rejects U+0000 (the NUL character) in record strings and field names before signing or committing a sequence. Correct the input and submit the event again. This also applies to nested objects and arrays. Existing pending records retain their original signed bytes across an upgrade.

Send the issued token as `Authorization: Bearer <token>`. The signed scope identifies the stream. `POST /api/v1/logs` accepts one v1 record. `POST /api/v1/logs/batch` accepts `{"records":[...]}` in ascending contiguous order for one stream. The server checks the scoped credential, enabled application, signed registry, key range, hash, Ed25519 signature and previous hash. The SQL transaction writes canonical evidence, decoded signature, projections and head together. A commit publishes an in-process notification for new records. [Wire protocol](protocol/v1.md) · [Ingestion OpenAPI](api/ingestion.openapi.yaml)

A 201 confirms new records. A 200 confirms identical historical delivery, including a retry signed by a rotated key within its former range. The batch response includes counts, per-record receipts and the committed head. A conflicting ID or sequence returns 409. Gap and predecessor conflicts also return the expected sequence and hash at the pre-request committed head. Failure anywhere in the batch rolls back its new suffix.

Defaults are 64 KiB per encoded record, 500 records per batch, 8 MiB per request, 2,000 requests per credential per second and 16 concurrent ingestion requests per API process. The Spring settings are `ingestion.record-bytes`, `ingestion.batch-count`, `ingestion.batch-bytes`, `ingestion.requests-per-second` and `ingestion.concurrent-requests`. The v1 wire record limit is 64 KiB. The Nginx proxy accepts bodies up to 8 MiB. Rate and capacity responses include `Retry-After`.

## Demo producer

For the Docker-enabled acceptance run, execute `./tests/check-demo.ps1` from PowerShell. It provisions a synthetic application in the isolated `ledgerlog-producer-test` project, enqueues two events while disconnected, recreates the producer on its existing volume, then checks four committed rows and the head hash against PostgreSQL. It retains its volumes. Stop its services with `docker compose -p ledgerlog-producer-test -f compose.yaml down`.

For the normal local project, start the stack and prepare its demo identity:

```powershell
docker compose up --build -d --wait frontend
docker compose build demo
$publicKey = (docker compose run --rm -T --no-deps demo init).Trim()
```

Use the registration walkthrough to create application `demo-payments`, stream `transactions` and key ID `demo-key-1` with that public key. In the walkthrough's authenticated PowerShell session, `$path` is the application URL and `$request` contains the session, organization and CSRF header. Issue the credential and pass its secret through standard input.

```powershell
$issued = Invoke-RestMethod "$path/credentials" @request -Body (@{streamIds=@('transactions')} | ConvertTo-Json)
$issued.token | docker compose run --rm -T --no-deps demo token
Remove-Variable issued
docker compose --profile demo up -d demo
```

The demo emits synthetic payment, order, inventory, refund and shipment events. `DEMO_STREAMS` is a comma-separated list of registered streams, `DEMO_RATE` is the aggregate event rate per second, and `DEMO_EVENTS` sets a finite count (zero runs continuously). Register the public key on each stream and issue a credential covering all of them. The `demo-state` volume contains the signing identity, token and one SQLite queue per stream. The `init` command reuses the existing identity and prints its public key. A halted queue can be retried explicitly with the demo's `resume` command after correcting its cause.
