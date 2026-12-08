# Local archives and offline verification

The local API can copy a checkpointed stream range to a compressed, versioned MinIO object. The verifier is a standalone Java 21 executable. Its inputs are the ZIP export, independently obtained public control keys and the protected receipt for the expected segment. The CLI makes no HTTP or database calls.

## Create and export a segment

Start the updated local stack from the `project/` folder with `docker compose up --build -d --wait`. The storage initializer sets archive permissions and Flyway installs the archive catalog. Preserve the new `archive-witness` volume along with the checkpoint witness, registry pins, database and MinIO versions.

1. Sign in as an operator or administrator. Use your existing session, CSRF token and `X-Organization-Id` header. Queue a full scan and wait for a verified checkpoint at the desired final sequence. For successive segments, keep the checkpoint immediately before the next range. Only witnessed boundaries are eligible. [Verification workflow](verification.md)
2. Send `POST /api/v1/archives` with `{"streamId":"<internal stream UUID>","firstSequence":1,"lastSequence":2}`. The first segment begins at 1. The next begins after the preceding segment. Choose an actual retained checkpoint for the end. An identical request returns the existing segment. A conflicting range or policy returns HTTP 409.
3. Inspect `GET /api/v1/archives` or `GET /api/v1/archives/{id}` in the same organization. The catalog identifies the range, exact object version, archive SHA-256 and retention date. To recheck integrity and eligibility, send `POST /api/v1/archives/{id}/verify`.
4. Download the verified ZIP using `POST /api/v1/exports` with `{"archiveId":"<archive UUID>"}`. For example, in the PowerShell session from the registration guide:

```powershell
Invoke-WebRequest "$api/exports" -Method Post -WebSession $browser -Headers $headers -ContentType 'application/json' -Body (@{archiveId=$archiveId} | ConvertTo-Json) -OutFile segment.zip
```

The online check reads the specific MinIO version, checks the independent receipt, verifies the archived signatures and compares the covered hot records. It checks the preceding cold segment for a later range. At the upper boundary it verifies the next signed hot record, a retained cold successor, or the current committed head. A missing version, broken link, substituted record or digest mismatch prevents export. A storage outage also prevents a successful result. [Archive HTTP contract](api/archives.openapi.yaml)

To reproduce the object-loss check, build the CLI as shown below, then run `pwsh -File tests/check-archive-loss.ps1`. The script starts a disposable project, exports two synthetic records, removes that project's exact archive object version and checks the API response. It stops the stack before checking the good and altered copies with the standalone JAR.

## Verify away from the stack

As the installation operator, obtain the public pins and receipt over your trusted host channel. Run this example from the `project/` folder with PowerShell 7 and the local Compose project selected. Substitute the external organization, application, stream and expected first sequence. The helper reads the two public pins and the receipt directly from their mounted volumes.

```powershell
./tools/copy-archive-trust.ps1 -Organization local -Application payment-service -Stream transactions -FirstSequence 1 -Destination ./audit-trust
mvn -pl libraries/archive -am package
java -jar libraries/archive/target/archive-0.1.0-cli.jar verify --archive segment.zip --trusted-keys audit-trust/trusted-keys.json --checkpoints audit-trust/checkpoints.json
```

Transfer the JAR and ZIP to an offline machine. Supply the two trust files from independently retained evidence for the expected installation, stream and range. Exit 0 reports the verified scope, inclusive sequence range and final hash. Exit 1 reports invalid or inaccessible evidence. Exit 2 prints command usage. A replacement key supplied by an archive author has no authority.

## Format, retention and recovery

A v1 ZIP has three ordered entries with fixed timestamps. `manifest.json` is canonical JSON with stream identity, inclusive bounds, registry revision and digest, SHA-256 references to both signed boundary checkpoints (null at genesis), and SHA-256 of the exact newline-delimited records. `registry.json` carries the original signed grant manifest. `records.ndjson` contains ordered canonical signed envelopes, each followed by LF. The independent receipt pins the complete compressed bytes, object version, registry digest and signed boundary checkpoints. The verifier resolves producer keys within the authorized sequence ranges of the pinned registry, checks every signature and predecessor hash, and requires the final hash to equal the independently signed checkpoint.

The current segment limit is 8 MiB of uncompressed record data. Use checkpoint intervals that fit the expected record sizes. A stream with an oversized gap between existing checkpoints needs a different segmentation strategy before that interval can be archived. Archive creation holds the stream head lock during verification and readback. Use a quiet interval for larger segments.

The default retention policy keeps hot rows. An operator can set `eligibleAfterMs` at creation to a UTC epoch millisecond instant. Once due, a successful check of the intact hot rows and retained object writes a create-once eligibility marker to the separate witness. This marker binds the effective date to the precise receipt. A wholly retired range can subsequently pass an archive check when that evidence and the cold boundaries still verify. Partial removal or disappearance before the marker fails verification. **No API, scheduled job or migration deletes hot records.** The ordinary log explorer and historical worker continue to operate on hot SQL rows. Use the archive endpoints and CLI for cold evidence. Keep hot rows when those workflows need the entire history.

Conditional object creation, SQL range uniqueness and exclusive receipt creation allow a retry after an interrupted publication. Retry the same range and retention policy. Preserve unexpected versions and receipt conflicts for investigation. Restore the SQL catalog, versioned objects, both witnesses and trusted pins to a consistent boundary. Administrators who can replace all local evidence share the installation trust boundary.

The prepared AWS Compose profile leaves the archive API disabled. A later archive deployment will need the archive-enabled image, scoped access to the archive prefix, protected receipt storage and read access to the independent checkpoint witness. Verify actual S3 retention and version readback as part of that live deployment.
