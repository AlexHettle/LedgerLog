# Register producers and manage their credentials and signing keys

The local API supports a session-based administrator workflow. A fresh migration creates the `local` organization, its `admin` membership and a bcrypt password hash. The initializer generates the password in the bootstrap volume. Normal restarts reuse the account, password and registry identity. The API mounts the signer and its independently pinned public key read-only. The producer supplies only its Ed25519 public key.

The machine-readable contract lists the session, application, stream, credential and key endpoints with their request and response schemas. [Registration OpenAPI](registration.openapi.yaml)

## Session

Use the same cookie jar for all requests. Fetch `GET /api/v1/auth/csrf`, then send the returned header name and token with `POST /api/v1/auth/login` as a URL-encoded form containing `username` and `password`. Success returns 204. Fetch a fresh CSRF token after login because authentication rotates the session security state. `GET /api/v1/auth/me` shows the username and organization memberships. `POST /api/v1/auth/logout` with CSRF ends the session.

The following PowerShell example applies once the local Docker stack is running. Set `$publicKey` to the producer's standard Base64 DER SubjectPublicKeyInfo. Run from the `project/` folder.

```powershell
$api = 'http://127.0.0.1:8080/api/v1'
$token = Invoke-RestMethod "$api/auth/csrf" -SessionVariable browser
$headers = @{ $token.headerName = $token.token }
$password = docker compose run --rm --no-deps --entrypoint cat migrate /run/bootstrap/bootstrap.password
try {
    Invoke-RestMethod "$api/auth/login" -Method Post -WebSession $browser -Headers $headers -Body @{username='admin'; password=$password}
} finally {
    Remove-Variable password
}
$token = Invoke-RestMethod "$api/auth/csrf" -WebSession $browser
$headers = @{ $token.headerName = $token.token; 'X-Organization-Id' = 'local' }
$request = @{ WebSession=$browser; Headers=$headers; ContentType='application/json'; Method='Post' }
$app = Invoke-RestMethod "$api/applications" @request -Body (@{applicationId='payment-service'} | ConvertTo-Json)
$path = "$api/applications/$($app.id)"
$stream = Invoke-RestMethod "$path/streams" @request -Body (@{streamId='transactions'} | ConvertTo-Json)
$key = @{ streamId=$stream.streamId; keyId='payment-key-01'; publicKey=$publicKey }
Invoke-RestMethod "$path/keys" @request -Body ($key | ConvertTo-Json)
Invoke-RestMethod "$path/keys?streamId=transactions" -WebSession $browser -Headers $headers
```

## Registration contract

Every registration operation checks the authenticated account’s current `ADMIN` membership in the organization selected by `X-Organization-Id`. The application route parameter is the returned internal UUID. The `applicationId` and `streamId` strings are the external identities carried in signed records.

| Request under `/api/v1` | Successful result |
| --- | --- |
| `POST /applications` with `applicationId` | 201 with internal UUID and external ID |
| `GET /applications` | Applications in the selected organization |
| `GET /applications/{id}` | Application UUID, external ID and ingestion flag `enabled`. Fresh and upgraded applications default to enabled. |
| `PATCH /applications/{id}` with `{"enabled":false}` or `{"enabled":true}` | 200 with the updated application. Disabling suspends authorization for new records across its streams. Existing credentials can still read their assigned heads, and historical keys remain discoverable. |
| `POST /applications/{id}/streams` with `streamId` | 201 with stream UUID, sequence zero and hash `GENESIS` |
| `GET /applications/{id}/streams` | Streams and current heads for this application |
| `POST /applications/{id}/keys` with `streamId`, `keyId`, `publicKey` | 201 after version 1 is published, read back, verified and activated. An identical retry returns 200. |
| `GET /applications/{id}/keys?streamId=...` | Verified grants in the latest registry, with inclusive sequence boundaries and revocation flags. A new stream returns an empty array. |
| `POST /applications/{id}/credentials` with `streamIds` | 201 with credential UUID, assigned external stream IDs and a one-time bearer token. Supply one or more distinct streams belonging to this application. |
| `GET /applications/{id}/credentials` | Credential UUIDs, assigned streams and revocation status. |
| `POST /applications/{id}/credentials/{credentialId}/revoke` | 204. Repeated revocation succeeds. |
| `GET /streams/{streamUUID}/head` | With `Authorization: Bearer <token>`, returns the external stream ID, committed sequence and head hash. An invalid or revoked token receives 401. A valid token outside its assigned stream receives 403. |
| `POST /applications/{id}/keys` with `streamId`, `keyId`, `publicKey`, `expectedVersion`, `expectedHead` | 200 with the new grant and verified manifest reference. Supply a fresh key ID and public key for this stream. |
| `POST /applications/{id}/keys/{keyId}/revoke` with `streamId`, `expectedVersion`, `expectedHead` | 200 with the resulting registry version, digest and grant list. For key IDs containing a slash, use `POST /applications/{id}/keys/revoke?keyId=...` with the same JSON body. |
| `GET /applications/{id}/key-registry?streamId=...` | Latest verified version, digest and grants. Add `&version=N` to inspect an earlier signed snapshot. |

Malformed IDs and public keys return 400. Missing authentication returns 401. Insufficient membership or a missing CSRF token returns 403. A resource outside the selected organization returns 404. Duplicate application or stream names and attempts to replace the first grant return 409. Unavailable, ambiguous or inconsistent registry evidence returns 503. On an interrupted publication, retry the exact key request.

Registration errors include a stable `code`, a `message` and a UUID `requestId`.

## Using credentials and rotating keys

A credential authenticates a producer to the API. The producer retains its Ed25519 private key to sign records. Capture the token from the issuance response in the producer's secret store. The server stores only a SHA-256 verifier of the random token. To replace a credential, issue a second one for the desired streams, confirm it can read their heads, then revoke the old credential.

For a signing-key rotation, pause signing and drain pending records first. Read the committed sequence from the stream listing or producer head endpoint, and the current version from the key registry. Submit both as preconditions. For example, at head 42 and registry version 1, send the following body to the application's keys endpoint, substituting the new public key.

```json
{
  "streamId": "transactions",
  "keyId": "payment-key-02",
  "publicKey": "<standard Base64 Ed25519 SubjectPublicKeyInfo>",
  "expectedVersion": 1,
  "expectedHead": 42
}
```

After a successful response, resume with the new key at sequence 43. The old key covers its original range through 42. A stale boundary or competing update returns 409. Read the head and registry again before planning a different update. The producer SDK queues signed events for delivery to the ingestion API.

Revoking the active key closes its grant at the committed head. New records require an active grant. Historical verification can still use the public key within its recorded range, and the latest grant flags that range as revoked. A key replaced or revoked before its first committed record has an empty range and appears only in earlier snapshots. Revoking an API credential independently disables requests using that token.

## Persistence and recovery

Flyway V2 adds organizations, accounts, memberships, applications, streams, heads and first producer grants. JDBC creates the stream and genesis head in a single transaction. First-key registration locks the stream head. Within that bounded registration operation, the API signs a version-1 manifest, conditionally creates it under the stream’s deterministic MinIO path, reads the exact retained version, and verifies scope, signature and grant before committing its SQL reference. The API storage identity has registry-prefix write privileges and no delete grant.

Flyway V3 adds credential verifiers, stream assignments and a digest reference for each later registry version. Each update holds the same stream head lock and publishes the next numbered signed document linked to its predecessor's digest. The API discovers retained revisions independently in MinIO, verifies the signed chain with the pinned root, and checks each committed SQL reference. The original version-1 path and grant remain readable. [Signed record protocol](../protocol/v1.md)

A published object can outlive a failed SQL transaction. Registry reads and signing-key authorization return 503 during that gap. Repeat the original mutation with the same key and boundary to verify and activate the retained document. A different transition returns 409. Missing revisions, delete markers, multiple object versions at one path or conflicting SQL references also block authorization.

## Verification

Run `mvn verify` from the root for the native suite. It exercises the HTTP security filters, Flyway V2 and V3 against H2, real Ed25519 signatures, concurrent registration and rotation, and retry recovery with an in-memory object store. The S3 adapter tests cover version discovery and ambiguous histories. The separate Docker test exercises credential use through Nginx and reads three registry revisions directly from MinIO with reader credentials and the pinned public key. Execution with PostgreSQL and MinIO is pending Docker installation.
