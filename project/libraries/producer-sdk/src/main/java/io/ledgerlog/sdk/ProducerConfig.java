package io.ledgerlog.sdk;

import io.ledgerlog.protocol.*;
import java.net.URI;
import java.nio.file.Path;
import java.time.Duration;
import java.util.Objects;

/** One sequencer and one SQLite database per registered stream. endpoint is the full POST /logs URI. */
public record ProducerConfig(URI endpoint, StreamScope scope, String keyId, SigningKeyProvider signer,
                             String bearerToken, Path database, int capacity, Duration timeout) {
    public ProducerConfig {
        Objects.requireNonNull(scope);
        Objects.requireNonNull(signer);
        Objects.requireNonNull(database);
        if (endpoint == null || !("http".equals(endpoint.getScheme()) || "https".equals(endpoint.getScheme()))
                || endpoint.getHost() == null || endpoint.getUserInfo() != null || endpoint.getFragment() != null)
            throw new IllegalArgumentException("Expected an HTTP(S) ingestion endpoint");
        if (keyId == null || keyId.isBlank() || bearerToken == null || bearerToken.isBlank()
                || capacity < 1 || timeout == null || timeout.isNegative() || timeout.isZero())
            throw new IllegalArgumentException("Invalid producer configuration");
    }
    @Override public String toString() { return "ProducerConfig[scope=" + scope + ", keyId=" + keyId + "]"; }
}
