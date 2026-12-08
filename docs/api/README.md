# HTTP contracts

All routes below use the same-origin `/api/v1` base. The OpenAPI documents can be opened independently. Keep the relative protocol schema directory alongside them when using a resolver.

| Caller and operation | Contract |
| --- | --- |
| Archive checkpointed ranges, verify hot and cold boundaries and export a portable bundle | [Local archives and export](archives.openapi.yaml) |
| Sign in, select an organization, register applications, streams and keys, issue or revoke credentials, read the producer head | [Registration and authentication](registration.openapi.yaml) |
| Submit signed records, retry and interpret receipts or conflicts | [Ingestion](ingestion.openapi.yaml) · [Version 1 wire protocol](../protocol/v1.md) |
| Queue or cancel jobs, inspect scan results and stream integrity, investigate findings | [Verification](verification.openapi.yaml) |
| Read readiness, search and subscribe to logs, inspect records, view analytics and change schedules | [Explorer and operations](explorer.openapi.yaml) |

Operator requests use the session cookie and organization header. Mutating browser requests also use the issued CSRF header. Producer submissions and scoped head reads use the producer's bearer credential. Readiness is anonymous. A per-record signature authenticates the original event across storage and retrieval. [Session and registration examples](admin-registration.md)
