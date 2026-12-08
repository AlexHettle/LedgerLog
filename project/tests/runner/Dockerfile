FROM node:22.22.0-bookworm-slim AS frontend
WORKDIR /suite/frontend
COPY frontend/package*.json ./
RUN npm ci --no-audit --no-fund
COPY frontend/ ./

FROM maven:3.9.11-eclipse-temurin-21 AS runner
RUN apt-get update && apt-get install -y --no-install-recommends python3 && rm -rf /var/lib/apt/lists/*
COPY --from=frontend /usr/local/bin/node /usr/local/bin/node
COPY --from=frontend /usr/local/lib/node_modules/npm /usr/local/lib/node_modules/npm
RUN ln -s /usr/local/lib/node_modules/npm/bin/npm-cli.js /usr/local/bin/npm
COPY --from=frontend /suite/frontend/node_modules /suite/frontend/node_modules
RUN /suite/frontend/node_modules/.bin/playwright install --with-deps --only-shell chromium
WORKDIR /suite
COPY libraries/pom.xml libraries/pom.xml
COPY libraries/crypto-core/pom.xml libraries/crypto-core/pom.xml
COPY libraries/protocol/pom.xml libraries/protocol/pom.xml
COPY libraries/archive/pom.xml libraries/archive/pom.xml
COPY libraries/producer-sdk/pom.xml libraries/producer-sdk/pom.xml
# Resolve the library reactor, JUnit provider and coverage reporter during the image build.
RUN for module in crypto-core protocol producer-sdk archive; do \
      mkdir -p libraries/$module/src/test/java; \
      echo 'class CacheTest { @org.junit.jupiter.api.Test void warmup() {} }' > libraries/$module/src/test/java/CacheTest.java; \
    done && mvn -B -ntp -Dspring-boot.repackage.skip=true -f libraries/pom.xml package && \
    rm -rf libraries/*/src libraries/*/target
COPY libraries/ libraries/
RUN mvn -B -ntp -f libraries/pom.xml -DskipTests install
WORKDIR /suite/backend
COPY backend/pom.xml .
RUN mkdir -p src/test/java && echo 'class CacheTest { @org.junit.jupiter.api.Test void warmup() {} }' > src/test/java/CacheTest.java && mvn -B -ntp test && rm -rf src target
COPY backend/src src
WORKDIR /suite/demo
COPY demo/pom.xml .
RUN mkdir -p src/test/java && echo 'class CacheTest { @org.junit.jupiter.api.Test void warmup() {} }' > src/test/java/CacheTest.java && mvn -B -ntp test && rm -rf src target
COPY demo/src src
WORKDIR /suite
COPY frontend/ frontend/
COPY tests/runner/report.py tests/runner/browser_trace.py tests/runner/required-tests.json tests/runner/smoke.test.mjs ./
ENTRYPOINT ["python3", "-u", "/suite/report.py"]
