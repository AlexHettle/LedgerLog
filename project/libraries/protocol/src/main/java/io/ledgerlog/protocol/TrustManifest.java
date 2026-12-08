package io.ledgerlog.protocol;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import io.ledgerlog.crypto.Ed25519;

import java.security.PublicKey;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

import static io.ledgerlog.protocol.WireFields.*;

/** Stream-scoped key history. A parsed manifest acquires authority only via its independently pinned root and reference. */
public record TrustManifest(long version, long previousVersion, String previousHash, List<Grant> keys) {
    public record Grant(String keyId, PublicKey publicKey, long fromSequence, Long throughSequence, boolean revoked) {}

    public TrustManifest {
        keys = List.copyOf(keys);
    }

    static TrustManifest read(ObjectNode body) {
        long version = integer(body, "version", 1);
        long prior = integer(body, "previousVersion", 0);
        require(prior == version - 1, "Invalid previous manifest version");
        String hash = text(body, "previousHash");
        previous(version, hash);
        JsonNode keys = body.path("keys");
        require(keys.isArray(), "Expected keys array");
        var grants = new ArrayList<Grant>();
        var ids = new HashSet<String>();
        long lastEnd = 0;
        for (JsonNode item : keys) {
            require(item.isObject(), "Expected key grant");
            ObjectNode key = (ObjectNode) item;
            exactly(key, Set.of("keyId", "publicKey", "fromSequence", "throughSequence", "revoked"));
            String id = identifier(text(key, "keyId"));
            require(ids.add(id), "Duplicate key ID");
            long start = integer(key, "fromSequence", 1);
            Long end = key.get("throughSequence").isNull() ? null : integer(key, "throughSequence", 1);
            require(start > lastEnd && (end == null || end >= start), "Invalid or overlapping key range");
            require(key.get("revoked").isBoolean(), "Expected revocation flag");
            grants.add(new Grant(id, Ed25519.decodePublicKey(text(key, "publicKey")), start, end,
                    key.get("revoked").booleanValue()));
            lastEnd = end == null ? Long.MAX_VALUE : end;
        }
        return new TrustManifest(version, prior, hash, grants);
    }
}
