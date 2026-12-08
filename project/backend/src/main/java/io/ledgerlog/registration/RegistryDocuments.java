package io.ledgerlog.registration;

import com.fasterxml.jackson.databind.ObjectMapper;
import io.ledgerlog.crypto.*;
import io.ledgerlog.protocol.*;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Profile;
import org.springframework.stereotype.Component;
import org.springframework.web.server.ResponseStatusException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.security.*;
import java.time.Instant;
import java.time.format.DateTimeFormatter;
import java.time.format.DateTimeFormatterBuilder;
import java.util.*;
import static org.springframework.http.HttpStatus.*;

@Component
@Profile({"api","worker"})
class RegistryDocuments {
    record Grant(String keyId, String publicKey, long fromSequence, Long throughSequence, boolean revoked) {}
    record Revision(long version, String digest, List<Grant> keys) {}
    static final Revision GENESIS = new Revision(0, "GENESIS", List.of());
    private static final DateTimeFormatter MILLIS = new DateTimeFormatterBuilder().appendInstant(3).toFormatter();
    final RegistryStore store;
    private final KeyPair root;
    private final PublicKey checkpointKey;
    private final Path registryPin;
    private final ObjectMapper json;

    RegistryDocuments(RegistryStore store, @Value("${registry.identity-file}") Path identity,
                      @Value("${registry.root-file}") Path pin, @Value("${checkpoint.root-file}") Path checkpointPin,ObjectMapper json,
                      org.springframework.core.env.Environment environment) throws Exception {
        this.store = store;
        this.registryPin=pin;
        this.checkpointKey=Ed25519.decodePublicKey(java.nio.file.Files.readString(checkpointPin).strip());
        this.root = environment.matchesProfiles("worker")
                ? new KeyPair(Ed25519.decodePublicKey(java.nio.file.Files.readString(pin).strip()), null)
                : RegistryIdentity.pinned(identity, pin);
        this.json = json;
    }

    void validateProducer(String encoded) {
        if (encoded == null || encoded.length() > 128) throw new ResponseStatusException(BAD_REQUEST, "Invalid public key");
        try {
            var key=Ed25519.decodePublicKey(encoded);
            if (root.getPublic().equals(key) || checkpointKey.equals(key))
                throw new ResponseStatusException(BAD_REQUEST, "Producer and control signing keys must be distinct");
        } catch (IllegalArgumentException e) { throw new ResponseStatusException(BAD_REQUEST, "Expected Ed25519 SPKI"); }
    }

    Revision publish(StreamScope scope, Revision previous, List<Grant> keys) {
        var manifest = json.createObjectNode();
        manifest.put("schemaVersion", 1).put("type", "TRUST_MANIFEST")
                .put("organizationId", scope.organizationId()).put("applicationId", scope.applicationId())
                .put("streamId", scope.streamId()).put("keyId", RegistryIdentity.KEY_ID)
                .put("version", previous.version()+1).put("previousVersion", previous.version())
                .put("previousHash", previous.digest()).put("timestamp", MILLIS.format(Instant.now()));
        manifest.set("keys", json.valueToTree(keys));
        byte[] signed = SignedDocuments.sign(DocumentType.TRUST_MANIFEST, manifest.toString().getBytes(StandardCharsets.UTF_8),
                (purpose, s, id) -> root.getPrivate());
        store.create(scope, previous.version()+1, signed);
        return read(scope, previous);
    }

    Revision read(StreamScope scope, Revision previous) {
        try {
            if (!root.getPublic().equals(Ed25519.decodePublicKey(java.nio.file.Files.readString(registryPin).strip()))) throw unavailable();
        } catch (java.io.IOException | IllegalArgumentException invalid) { throw unavailable(); }
        long version = previous.version()+1;
        byte[] bytes = store.read(scope, version).orElseThrow(RegistryDocuments::unavailable);
        String digest = Sha256Hasher.hash(bytes);
        try {
            var manifest = SignedDocuments.openManifest(bytes, (purpose, s, id, v) ->
                    RegistryIdentity.KEY_ID.equals(id) ? Optional.of(root.getPublic()) : Optional.empty(), scope, version, digest);
            if (!manifest.previousHash().equals(previous.digest())) throw unavailable();
            var keys = manifest.keys().stream().map(g -> new Grant(g.keyId(),
                    Base64.getEncoder().encodeToString(g.publicKey().getEncoded()), g.fromSequence(), g.throughSequence(), g.revoked())).toList();
            for (var grant:manifest.keys()) if (grant.publicKey().equals(root.getPublic()) || grant.publicKey().equals(checkpointKey))
                throw unavailable();
            if (version == 1 && (keys.size() != 1 || keys.getFirst().fromSequence()!=1 ||
                    keys.getFirst().throughSequence()!=null || keys.getFirst().revoked())) throw unavailable();
            return new Revision(version, digest, keys);
        } catch (IllegalArgumentException invalid) { throw unavailable(); }
    }

    static ResponseStatusException unavailable() {
        return new ResponseStatusException(SERVICE_UNAVAILABLE, "Registry history or activation cannot be verified");
    }
}
