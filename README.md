# <img src="project/frontend/src/ledgerlog-mark.svg" alt="" width="40" height="40" align="absmiddle"> LedgerLog

A tamper-evident log explorer for developers and operators. Search for an event, open the record your application signed, and check whether the stored history still tells the same story.

**New to LedgerLog?** [Start the console](#getting-started), then [create your first stream and send a log entry](#create-your-first-stream-and-send-a-log-entry) with the included demo producer.

![LedgerLog’s live log explorer showing three signed events from the synthetic payment service](docs/screenshots/live.png)

**Try it with a synthetic payment in the demo.** The demo signs a USD 50,000 payment, then changes the searchable amount to USD 5,000. LedgerLog flags the difference. Open the finding and you can see the original amount, the affected record, and the check that caught the change. [Jump to the walkthrough](#follow-a-synthetic-payment)

## Table of contents

- [Why LedgerLog?](#why-ledgerlog)
- [Requirements](#requirements)
- [Getting started](#getting-started)
- [Create your first stream and send a log entry](#create-your-first-stream-and-send-a-log-entry)
- [Follow a synthetic payment](#follow-a-synthetic-payment)
- [Features](#features)
- [Development and testing](#development-and-testing)
- [Troubleshooting](#troubleshooting)
- [Benchmarks](#benchmarks)
- [License](#license)

---

## Why LedgerLog?

A support engineer looking up a transaction usually starts with a search result. If someone later changes the amount in the database, how can the engineer tell which amount the application originally recorded? LedgerLog keeps the signed event alongside the fields used for search, so an operator can compare the two.

| Question | Where to look |
| --- | --- |
| What did the application send? | Open the record in **Log explorer** to inspect its signed payload, signature, and position in the stream. |
| Has part of the history disappeared? | Run a full scan in **Verification jobs**. A separately stored, signed checkpoint records how far the stream had already reached. |
| What did the scan find, and who followed up? | Open **Integrity center** to inspect the affected sequence, acknowledge the finding, and add investigation notes. |
| Can someone check the evidence after shutdown? | Export a verified archive and use the standalone Java verifier with independently obtained public keys and checkpoint evidence. |

LedgerLog checks what the producer signed. Whether the payment actually took place is a question for the payment system. The local installation trusts the Docker host and its administrators, and a checkpoint can detect a missing tail only through the sequence it witnessed. [Architecture diagrams](docs/architecture.md) · [Trust model and recovery](docs/operations.md)

## Requirements

| To do this | You need |
| --- | --- |
| Run the console or the containerized test suite | Docker with Linux containers, BuildKit, and Docker Compose v2.39.4 or compatible. On Windows, start Docker Desktop in Linux container mode. |
| Use the Windows build and test launchers | Docker Desktop, JDK 21, and Maven on your PATH. Run `mvn -v` to confirm Maven sees Java 21. |
| Run the guided payment demo | Docker and PowerShell 7 (`pwsh`). |
| Verify an exported archive offline | Java 21, the verifier JAR, the exported ZIP, and its independent trust files. |

The local setup runs entirely on your machine. The first build needs internet access to download dependencies and compile MinIO. Subsequent builds reuse Docker’s cache.

## Getting started

1. **Open the project.** Clone the repository or choose **Code → Download ZIP** on GitHub and extract it. Start Docker Desktop.
2. **Build and run on Windows.** Double-click **Build LedgerLog.exe**. When it reports success, double-click **Run LedgerLog.exe**. Run starts the built images, waits for the services to become healthy, and opens the console in your browser. On later starts, double-click Run again. Rebuild after changing the source.

   **Terminal alternative.** From the repository root, run `cd project`, then `docker compose up --build -d --wait frontend worker`. Run the remaining terminal commands in this guide from `project/`.

3. **Get your local password.** The first startup generates one for the `admin` account. Open a private terminal in `project/` and run the following command.

   ```sh
   docker compose run --rm -T --no-deps --entrypoint cat migrate /run/bootstrap/bootstrap.password
   ```

4. **Open the console.** Visit [LedgerLog on localhost](http://127.0.0.1:8080) and sign in as `admin`. The [health page](http://127.0.0.1:8080/health) shows **Services online** when the API can reach PostgreSQL and MinIO.
5. **Try it.** Keep the console running and follow [Create your first stream and send a log entry](#create-your-first-stream-and-send-a-log-entry).

When you’re finished, run `docker compose down` from `project/` to stop the stack. Your records and credentials stay in their named volumes for the next start.

## Create your first stream and send a log entry

A stream is a named log within an application. One application can have separate streams for payments, orders, and inventory. In this example, you’ll create a `payments` stream in your own console. The included demo producer signs and sends one synthetic payment, so you can try the whole workflow without writing Java.

Start with the console running, sign in as `admin` in the `local` organization, and open Windows PowerShell in the `project/` folder beside `compose.yaml`. Keep both windows open.

1. **Create the application and stream in the browser.** Open **Applications**. Enter `my-first-app` in **Application ID** and click **Register application**. Under **Streams**, enter `payments` in **New stream ID** and click **Add stream**. You should see `payments` under **Manage stream** with **Head 0**, meaning the stream is empty.

2. **Get the demo’s public signing key.** Run these lines in PowerShell. The second line copies the public key to your clipboard.

   ```powershell
   docker compose build demo
   (docker compose run --rm -T --no-deps -e DEMO_STATE=/state/first-stream demo init).Trim() | Set-Clipboard
   ```

3. **Register the key in the browser.** With `my-first-app` and `payments` selected, find **Signing keys**. Enter `demo-key-1` in **Key ID**, paste the clipboard contents into **Ed25519 public key (SPKI Base64)**, and click **Register key**. This lets LedgerLog recognize events signed by this producer.

4. **Give the producer permission to send.** Under **Producer credentials**, select `payments` in **Authorized streams** and click **Issue credential**. Copy the full token beginning with `llp_` while it’s visible. Run this line in PowerShell to pass it to the demo through standard input. The token stays out of your command history.

   ```powershell
   (Get-Clipboard -Raw).Trim() | docker compose run --rm -T --no-deps -e DEMO_STATE=/state/first-stream demo token
   ```

5. **Send one event.** Run this command once and wait for it to finish.

   ```powershell
   docker compose run --rm -T --no-deps -e DEMO_STATE=/state/first-stream -e DEMO_APPLICATION=my-first-app -e DEMO_STREAMS=payments -e DEMO_EVENTS=1 demo run
   ```

6. **Find your entry.** Open **Log explorer**, enter `my-first-app` in **Application**, and click **Search**. You should see **PAYMENT_PROCESSED** in the `payments` stream at **sequence 1**. Click the event to see the signed payload, including `"amount": 50000` and `"currency": "USD"`.

## Follow a synthetic payment

With Docker running, execute this from `project/`. The script starts its own temporary installation, runs Chromium in the background, and saves screenshots of the investigation.

```powershell
pwsh -File demo/release.ps1
```

1. **Watch the payment arrive.** The Java SDK signs three sample events. The explorer displays them live, including the USD 50,000 payment.
2. **Inspect the changed amount.** The demo edits the indexed amount to USD 5,000. A scheduled scan opens a finding for sequence 1. The signed payload still says USD 50,000.
3. **See how a missing record is found.** The demo restores the amount, then removes the third record and rewinds the stream head. The remaining two records still link together, but the checkpoint remembers sequence 3.

The script prints the results folder and removes its temporary stack. Open `live.png` to see the payment arrive, `signed.png` to inspect the original amount, and `finding.png` to see the investigation. The run results are in `summary.json`. [Walkthrough and expected results](docs/release.md)

![The integrity finding for the altered payment in the demo](docs/screenshots/finding.png)

## Features

### Sign events in your Java application

The SDK signs each event with the producer’s Ed25519 key and links it to the preceding event. It saves the signed bytes in a local SQLite queue before returning the event ID. If the connection drops, reopening the same queue lets delivery resume in order.

With a registered stream and a configured producer, the following call records a payment.

```java
try (var logger = new ProducerLogger(config)) {
    UUID id = logger.info("PAYMENT_PROCESSED", Map.of("amount", 50000, "currency", "USD"));
    boolean delivered = logger.flush(Duration.ofSeconds(15));
}
```

Install the SDK locally with `mvn -f libraries/pom.xml install`, then add `io.ledgerlog:producer-sdk:0.1.0` to your application. You can scope delivery credentials by stream, rotate signing keys, and revoke access. [Signed event format](docs/protocol/v1.md)

### Search and investigate

Filter by application, stream, level, or event. Search text or match a payload field, then open a result to inspect its signature and neighboring hashes. Live updates let you follow new arrivals while the worker runs scheduled or on-demand scans. Findings retain their investigation history across sessions. [Explorer API](docs/api/explorer.openapi.yaml) · [Verification API](docs/api/verification.openapi.yaml)

### Take the evidence offline

An operator can archive a contiguous range of records ending at a verified checkpoint. The archive API checks the exact stored object version before exporting a ZIP. On another machine, the verifier checks the signatures, hash links, and checkpoint boundaries using trusted public keys and the receipt for that archive segment. Obtain these trust files independently of the ZIP. The database and console can both be offline during verification. [Offline verification instructions](docs/archives.md) · [Archive and export API](docs/api/archives.openapi.yaml)

## Development and testing

The three Windows launchers are beside this README. Source and build configuration are in `project/`, guides are in `docs/`, and the Docker suite writes reports to `test-results/`. Each launcher keeps its window open when double-clicked. Pass `--no-pause` for unattended use.

| Launcher | What it does |
| --- | --- |
| **Build LedgerLog.exe** | Packages the Java modules and offline verifier, then builds the local Docker images, including the frontend and demo. |
| **Run LedgerLog.exe** | Starts the built stack and opens the console at its configured local port. With `--no-pause` it prints the address for automation. |
| **Test LedgerLog.exe** | Runs Maven with the PostgreSQL Testcontainers tests, then runs the Docker suite in a disposable project and cleans it up. You can run it before running Build. |

**From a terminal in `project/`**, run the Java tests with `mvn verify`. To include PostgreSQL through Testcontainers, start Docker and run `mvn "-Dtest=*Test,PostgresRegistrationIT" verify`. Run the containerized suite from the same directory.

```sh
docker compose -p ledgerlog-test -f compose.test.yaml run --build --rm test-suite
```

The Docker suite exercises the SDK, backend, database, object storage, browser, and process recovery. Open the printed summary under the top-level `test-results/suite-*/summary.txt` for pass counts and coverage, or `browser/html/index.html` inside that run for the Playwright report. Maven writes each module’s results to `target/surefire-reports/`. After running the Docker suite manually, remove its disposable resources with `docker compose -p ledgerlog-test -f compose.test.yaml down -v`.

For live development, run `docker compose -f compose.yaml -f compose.dev.yaml up --build --watch`. The archive-loss rehearsal and million-record benchmarks are separate runs. [Archive rehearsal script](project/tests/check-archive-loss.ps1) · [Benchmark script](project/benchmarks/run.ps1) · [Windows launcher source](project/tools/windows/Launcher.cs)

## Troubleshooting

| What you see | What to do |
| --- | --- |
| The launcher cannot reach Docker | Start Docker Desktop, wait for the engine, and run `docker info`. On Windows, check that the engine is using Linux containers. |
| Port 8080 is in use | Put `LEDGERLOG_PORT=8081` in a `.env` file beside `compose.yaml`, rerun the startup command, and open the console on port 8081. |
| Startup is taking a long time | Run `docker compose ps -a`. The credential, migration, and storage initializers should exit with code 0. Check `docker compose logs api worker migrate storage-init` if a service stays unhealthy. |
| The explorer is empty after setup | A fresh installation starts with an empty ledger. To see an event in your own console, follow [Create your first stream and send a log entry](#create-your-first-stream-and-send-a-log-entry). The guided payment demo uses its own temporary installation. |
| Maven is missing or reports the wrong Java version | Install a JDK 21 and Maven, update PATH and `JAVA_HOME`, then open a new terminal and check `mvn -v`. |

## Benchmarks

On the local benchmark machine, the project's read-only audit script verified the signatures and hash links of one million records across 101 streams. The revised build sustained 424.5 records per second against a target of 1,000. Across 40 application-filtered browse requests with a warm database cache, the 95th-percentile response time was 43.2 ms. [Benchmark measurements](docs/benchmarks.md)

## License

LedgerLog's original code, including the Java producer SDK, is licensed under the Apache License, Version 2.0. MinIO Server and MinIO Client (`mc`) have their own license. [LedgerLog license](LICENSE) · [MinIO and mc notices](docs/third-party-notices.md)
