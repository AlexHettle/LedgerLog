FROM node:22.22.0-bookworm-slim AS development
WORKDIR /work
COPY frontend/package*.json ./
RUN npm ci --no-audit --no-fund
COPY frontend/ ./
CMD ["npm", "run", "dev"]

FROM development AS build
RUN npm run typecheck && npm run build

FROM nginxinc/nginx-unprivileged:1.28.0-alpine
COPY infrastructure/nginx/default.conf /etc/nginx/conf.d/default.conf
COPY --from=build /work/dist /usr/share/nginx/html
