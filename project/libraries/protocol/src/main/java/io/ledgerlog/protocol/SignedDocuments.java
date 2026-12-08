package io.ledgerlog.protocol;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import io.ledgerlog.crypto.CanonicalJsonSerializer;
import io.ledgerlog.crypto.Ed25519;
import io.ledgerlog.crypto.Sha256Hasher;

import java.security.PublicKey;
import java.util.Optional;
import java.util.Set;
import java.util.regex.Pattern;

import static io.ledgerlog.protocol.WireFields.*;

/** Version 1 wire operations. All byte arrays are complete UTF-8 JSON documents. */
public final class SignedDocuments {
    private static final int RECORD_LIMIT = 64 * 1024;
    private static final int CONTROL_LIMIT = 1024 * 1024;
    private static final Pattern UUID = Pattern.compile("[0-9a-fA-F]{8}(?:-[0-9a-fA-F]{4}){3}-[0-9a-fA-F]{12}");
    private static final Set<String> LEVELS = Set.of("TRACE", "DEBUG", "INFO", "WARN", "ERROR", "FATAL");
    private static final Set<String> RECORD_FIELDS = Set.of("schemaVersion", "id", "organizationId", "applicationId",
            "streamId", "sequence", "timestamp", "level", "event", "payload", "previousHash", "keyId");
    private static final Set<String> CHECKPOINT_FIELDS = Set.of("schemaVersion", "type", "organizationId",
            "applicationId", "streamId", "latestSequence", "latestHash", "timestamp", "keyId");
    private static final Set<String> MANIFEST_FIELDS = Set.of("schemaVersion", "type", "organizationId",
            "applicationId", "streamId", "version", "previousVersion", "previousHash", "keys", "timestamp", "keyId");

    private SignedDocuments() {}

    public static byte[] sign(DocumentType type, byte[] unsignedJson, SigningKeyProvider provider) {
        Envelope document = parse(type, unsignedJson, false);
        ObjectNode body = document.body();
        if (type == DocumentType.RECORD) requireStorableText(body);
        byte[] canonical = document.canonicalBytes();
        if (type == DocumentType.RECORD) body.put("hash", Sha256Hasher.hash(canonical));
        body.put("signature", Ed25519.sign(canonical, provider.signingKey(type, document.scope(), document.keyId())));
        byte[] signed = CanonicalJsonSerializer.encode(body);
        checkSize(type, signed);
        return signed;
    }

    // PostgreSQL text and jsonb cannot store U+0000. Check before signing so a
    // producer never commits an undeliverable sequence to its durable queue.
    private static void requireStorableText(JsonNode node) {
        if (node.isTextual()) {
            require(node.textValue().indexOf('\0') < 0, "Record strings cannot contain U+0000");
        } else if (node.isObject()) {
            node.properties().forEach(field -> {
                require(field.getKey().indexOf('\0') < 0, "Record field names cannot contain U+0000");
                requireStorableText(field.getValue());
            });
        } else if (node.isArray()) {
            node.forEach(SignedDocuments::requireStorableText);
        }
    }

    public static VerificationResult verify(DocumentType type, byte[] wire, TrustedKeys trust) {
        Envelope document;
        try {
            document = parse(type, wire, true);
        } catch (IllegalArgumentException e) {
            return VerificationResult.INVALID_SCHEMA;
        }
        return verifyEnvelope(type, document, trust);
    }

    /** Strict record schema and canonical evidence. The caller must verify the signature against its registry. */
    public static Envelope readRecord(byte[] wire) {
        return parse(DocumentType.RECORD, wire, true);
    }

    /** Read key material only after checking its signature and an independently supplied reference. */
    public static TrustManifest openManifest(byte[] wire, TrustedKeys root, StreamScope scope,
                                            long expectedVersion, String expectedDigest) {
        Envelope document = parse(DocumentType.TRUST_MANIFEST, wire, true);
        require(scope.equals(document.scope()) && expectedVersion == document.position(), "Unexpected manifest");
        ObjectNode signedManifest = document.body().deepCopy().put("signature", document.signature());
        require(Sha256Hasher.hash(CanonicalJsonSerializer.encode(signedManifest)).equals(expectedDigest),
                "Manifest reference mismatch");
        require(verifyEnvelope(DocumentType.TRUST_MANIFEST, document, root) == VerificationResult.VERIFIED,
                "Untrusted manifest signature");
        return document.manifest();
    }

    static VerificationResult verifyEnvelope(DocumentType type, Envelope document, TrustedKeys trust) {
        byte[] canonical = document.canonicalBytes();
        if (type == DocumentType.RECORD && !Sha256Hasher.hash(canonical).equals(document.hash())) {
            return VerificationResult.HASH_MISMATCH;
        }
        Optional<PublicKey> key = trust.resolve(type, document.scope(), document.keyId(), document.position());
        if (key.isEmpty()) return VerificationResult.UNKNOWN_KEY;
        return Ed25519.verify(canonical, document.signature(), key.get())
                ? VerificationResult.VERIFIED : VerificationResult.INVALID_SIGNATURE;
    }

    public record Envelope(ObjectNode body, StreamScope scope, String keyId, long position, String hash,
                    String signature, TrustManifest manifest) {
        public byte[] canonicalBytes() { return CanonicalJsonSerializer.encode(body); }
    }

    static Envelope parse(DocumentType type, byte[] json, boolean signed) {
        checkSize(type, json);
        ObjectNode body = CanonicalJsonSerializer.parseProtocolObject(json);
        String hash = null;
        String signature = null;
        if (signed) {
            signature = text(body, "signature");
            body.remove("signature");
            if (type == DocumentType.RECORD) {
                hash = text(body, "hash");
                require(HASH.matcher(hash).matches(), "Invalid record hash");
                body.remove("hash");
            }
        }
        require(integer(body, "schemaVersion", 1) == 1, "Unsupported schema version");
        StreamScope scope = new StreamScope(text(body, "organizationId"), text(body, "applicationId"), text(body, "streamId"));
        String keyId = identifier(text(body, "keyId"));
        timestamp(text(body, "timestamp"));
        if (type != DocumentType.RECORD) require(type.name().equals(text(body, "type")), "Wrong document type");
        TrustManifest manifest = null;
        long position;
        switch (type) {
            case RECORD -> {
                exactly(body, RECORD_FIELDS);
                require(UUID.matcher(text(body, "id")).matches(), "Expected UUID");
                require(LEVELS.contains(text(body, "level")), "Unknown log level");
                identifier(text(body, "event"));
                require(body.get("payload").isObject(), "Expected payload object");
                position = integer(body, "sequence", 1);
                previous(position, text(body, "previousHash"));
            }
            case STREAM_CHECKPOINT -> {
                exactly(body, CHECKPOINT_FIELDS);
                position = integer(body, "latestSequence", 1);
                require(HASH.matcher(text(body, "latestHash")).matches(), "Invalid checkpoint hash");
            }
            case TRUST_MANIFEST -> {
                exactly(body, MANIFEST_FIELDS);
                manifest = TrustManifest.read(body);
                position = manifest.version();
            }
            default -> throw new AssertionError(type);
        }
        return new Envelope(body, scope, keyId, position, hash, signature, manifest);
    }

    private static void checkSize(DocumentType type, byte[] bytes) {
        require(bytes != null && bytes.length > 0 && bytes.length <= (type == DocumentType.RECORD ? RECORD_LIMIT : CONTROL_LIMIT),
                "Document outside wire size limit");
    }
}
