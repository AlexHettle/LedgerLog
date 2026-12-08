FROM node:22.22.0-bookworm-slim AS node
FROM postgres:17.9-bookworm
COPY --from=node /usr/local/bin/node /usr/local/bin/node

