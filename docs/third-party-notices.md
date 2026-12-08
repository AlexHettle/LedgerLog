# Third-party notices

The local Docker setup uses MinIO Server for S3-compatible object storage and MinIO Client (`mc`) to configure that storage. The LedgerLog source ZIP includes the Dockerfile that downloads and builds both programs from the revisions listed below. [Docker build recipe](../project/infrastructure/local/minio.Dockerfile)

| Component | Upstream source revision | Upstream license |
| --- | --- | --- |
| MinIO Server | [`9e49d5e7a648f00e26f2246f4dc28e6b07f8c84a`](https://github.com/minio/minio/tree/9e49d5e7a648f00e26f2246f4dc28e6b07f8c84a) | [GNU Affero General Public License, version 3](https://github.com/minio/minio/blob/9e49d5e7a648f00e26f2246f4dc28e6b07f8c84a/LICENSE) |
| MinIO Client (`mc`) | [`7394ce0dd2a80935aded936b09fa12cbb3cb8096`](https://github.com/minio/mc/tree/7394ce0dd2a80935aded936b09fa12cbb3cb8096) | [GNU Affero General Public License, version 3](https://github.com/minio/mc/blob/7394ce0dd2a80935aded936b09fa12cbb3cb8096/LICENSE) |

Both programs credit MinIO, Inc. Their source headers permit use under version 3 of the GNU Affero General Public License or any later version. [Server copyright notice](https://github.com/minio/minio/blob/9e49d5e7a648f00e26f2246f4dc28e6b07f8c84a/main.go) · [Client copyright notice](https://github.com/minio/mc/blob/7394ce0dd2a80935aded936b09fa12cbb3cb8096/main.go)
