# syntax=docker/dockerfile:1.7.1
# The upstream binary distribution is unavailable. Build the community releases
# from their upstream Go modules and verify the downloaded archives before use.
FROM golang:1.24.8-bookworm AS source
ENV CGO_ENABLED=0 GOTOOLCHAIN=local
WORKDIR /src
FROM source AS server
ADD --checksum=sha256:45521908307306e925c98d629e1c17d78c8b72b6ee242b1bfb1409f7d8ee5841 https://codeload.github.com/minio/minio/tar.gz/9e49d5e7a648f00e26f2246f4dc28e6b07f8c84a /tmp/src.tgz
RUN tar xzf /tmp/src.tgz --strip-components=1 && go build -mod=readonly -trimpath -ldflags="-s -w -X github.com/minio/minio/cmd.Version=2025-10-15T17:29:55Z -X github.com/minio/minio/cmd.ReleaseTag=RELEASE.2025-10-15T17-29-55Z" -o /minio .
FROM source AS client
ADD --checksum=sha256:95cd293c7119f16921a6dc515a1fb74a2227f19fd994b9c8b770a154e802ac44 https://codeload.github.com/minio/mc/tar.gz/7394ce0dd2a80935aded936b09fa12cbb3cb8096 /tmp/src.tgz
RUN tar xzf /tmp/src.tgz --strip-components=1 && go build -mod=readonly -trimpath -ldflags="-s -w" -o /mc .

FROM busybox:1.37.0 AS runtime
ENV HOME=/tmp
COPY --from=client /mc /bin/mc
FROM runtime AS minio
COPY --from=server /minio /bin/minio
RUN mkdir /data && chown 10001:10001 /data
USER 10001:10001
ENTRYPOINT ["/bin/minio"]
