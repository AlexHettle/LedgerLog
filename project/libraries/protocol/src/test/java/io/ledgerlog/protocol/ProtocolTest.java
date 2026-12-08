package io.ledgerlog.protocol;

import com.fasterxml.jackson.databind.*;
import com.fasterxml.jackson.databind.node.*;
import io.ledgerlog.crypto.*;
import org.junit.jupiter.api.*;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.*;

import java.nio.charset.StandardCharsets;
import java.security.*;
import java.security.spec.PKCS8EncodedKeySpec;
import java.util.*;
import java.util.function.Consumer;
import java.util.stream.Stream;

import static io.ledgerlog.protocol.DocumentType.*;
import static io.ledgerlog.protocol.VerificationResult.*;
import static org.junit.jupiter.api.Assertions.*;

class ProtocolTest {
    private static final ObjectMapper JSON = new ObjectMapper();
    private static final StreamScope SCOPE = new StreamScope("org-001", "payments", "transactions");
    private static final HashChainValidator.Head GENESIS = HashChainValidator.Head.genesis(SCOPE);
    private static JsonNode vectors;
    private static PrivateKey producer;
    private static TrustedKeys trust;

    @BeforeAll
    static void load() throws Exception {
        try (var stream = ProtocolTest.class.getResourceAsStream("/vectors/v1.json")) {
            vectors = JSON.readTree(Objects.requireNonNull(stream));
        }
        producer = KeyFactory.getInstance("Ed25519").generatePrivate(new PKCS8EncodedKeySpec(HexFormat.of().parseHex(
                "302e020100300506032b6570042204209d61b19deffd5a60ba844af492ec2cc44449c5697b326919703bac031cae7f60")));
        trust = (type, scope, id, position) -> {
            if (!scope.equals(SCOPE)) return Optional.empty();
            String role = switch (type) {
                case RECORD -> "producer";
                case STREAM_CHECKPOINT -> "checkpoint";
                case TRUST_MANIFEST -> "registry";
            };
            if (!id.equals(role + "-1")) return Optional.empty();
            return Optional.of(Ed25519.decodePublicKey(vectors.get("publicKeys").get(role).textValue()));
        };
    }

    private static ObjectNode signed(String name) { return vectors.required(name).required("signed").deepCopy(); }
    private static byte[] bytes(String s) { return s.getBytes(StandardCharsets.UTF_8); }
    private static byte[] wire(String name) { return bytes(signed(name).toString()); }
    private static ObjectNode body(String name) {
        ObjectNode body = signed(name);
        body.remove(List.of("hash", "signature"));
        return body;
    }

    @ParameterizedTest
    @CsvSource({"first,RECORD", "next,RECORD", "checkpoint,STREAM_CHECKPOINT", "manifest,TRUST_MANIFEST"})
    void matchesIndependentWireVectors(String name, DocumentType type) throws Exception {
        var unsigned = body(name);
        assertArrayEquals(bytes(vectors.get(name).get("canonical").textValue()), CanonicalJsonSerializer.encode(unsigned));
        assertEquals(VERIFIED, SignedDocuments.verify(type, bytes(JSON.writerWithDefaultPrettyPrinter().writeValueAsString(signed(name))), trust));
        assertEquals(UNKNOWN_KEY, SignedDocuments.verify(type, wire(name), (p,s,k,n) -> Optional.empty()));
        if (type == RECORD) {
            byte[] output = SignedDocuments.sign(type, bytes(unsigned.toString()), (purpose,scope,id) -> {
                assertEquals(RECORD, purpose); assertEquals(SCOPE, scope); assertEquals("producer-1", id);
                return producer;
            });
            assertArrayEquals(CanonicalJsonSerializer.encode(signed(name)), output);
        }
    }

    @Test
    void alteredAmountRemainsInvalidEvenAfterRehashing() {
        var changed = signed("first");
        ((ObjectNode) changed.get("payload")).put("amount", 5000);
        assertEquals(HASH_MISMATCH, SignedDocuments.verify(RECORD, bytes(changed.toString()), trust));
        byte[] recomputed = bytes(vectors.get("changedWithRecomputedHash").toString());
        assertEquals(INVALID_SIGNATURE, SignedDocuments.verify(RECORD, recomputed, trust));
        assertEquals(new HashChainValidator.Step(INVALID_SIGNATURE, GENESIS), HashChainValidator.advance(GENESIS, recomputed, trust));
        TrustedKeys wrong = (p,s,k,n) -> trust.resolve(STREAM_CHECKPOINT, s, "checkpoint-1", n);
        assertEquals(INVALID_SIGNATURE, SignedDocuments.verify(RECORD, wire("first"), wrong));
    }

    @Test
    void chainsOnlyValidRecordsFromTheExpectedStreamAndHead() {
        var first = HashChainValidator.advance(GENESIS, wire("first"), trust);
        assertEquals(VERIFIED, first.result());
        assertEquals(new HashChainValidator.Head(SCOPE, 1, signed("first").get("hash").textValue()), first.head());
        assertEquals(new HashChainValidator.Step(MISSING_RECORD, GENESIS), HashChainValidator.advance(GENESIS, wire("next"), trust));
        assertEquals(new HashChainValidator.Step(OUT_OF_ORDER, first.head()), HashChainValidator.advance(first.head(), wire("first"), trust));
        assertEquals(VERIFIED, HashChainValidator.advance(first.head(), wire("next"), trust).result());
        var wrong = new HashChainValidator.Head(SCOPE, 1, "0".repeat(64));
        assertEquals(new HashChainValidator.Step(CONFLICTING_RECORD, wrong), HashChainValidator.advance(wrong, wire("first"), trust));
        assertEquals(new HashChainValidator.Step(BROKEN_CHAIN, wrong), HashChainValidator.advance(wrong, wire("next"), trust));
        var other = HashChainValidator.Head.genesis(new StreamScope("org-002", "payments", "transactions"));
        assertEquals(new HashChainValidator.Step(WRONG_STREAM, other), HashChainValidator.advance(other, wire("first"), trust));
        assertEquals(new HashChainValidator.Step(INVALID_SCHEMA, GENESIS), HashChainValidator.advance(GENESIS, bytes("{}"), trust));
    }

    @Test
    void manifestsRequireAnIndependentReferenceAndPurposeSpecificRoot() {
        String digest = vectors.get("manifestDigest").textValue();
        var manifest = SignedDocuments.openManifest(wire("manifest"), trust, SCOPE, 1, digest);
        assertEquals(1, manifest.version());
        assertEquals("producer-1", manifest.keys().getFirst().keyId());
        assertThrows(IllegalArgumentException.class, () -> SignedDocuments.openManifest(wire("manifest"), trust, SCOPE, 2, digest));
        assertThrows(IllegalArgumentException.class, () -> SignedDocuments.openManifest(wire("manifest"), trust, SCOPE, 1, "0".repeat(64)));
        assertThrows(IllegalArgumentException.class, () -> SignedDocuments.openManifest(wire("manifest"), (p,s,k,n) -> Optional.empty(), SCOPE, 1, digest));
        assertEquals(INVALID_SCHEMA, SignedDocuments.verify(STREAM_CHECKPOINT, wire("manifest"), trust));
        assertEquals(INVALID_SCHEMA, SignedDocuments.verify(TRUST_MANIFEST, wire("first"), trust));
    }

    @ParameterizedTest
    @CsvSource({"checkpoint,STREAM_CHECKPOINT,2", "manifest,TRUST_MANIFEST,1"})
    void signsControlDocumentsAndBindsEveryField(String name, DocumentType type, long expectedPosition) throws Exception {
        var key = KeyPairGenerator.getInstance("Ed25519").generateKeyPair();
        byte[] signed = SignedDocuments.sign(type, bytes(body(name).toString()), (p,s,k) -> key.getPrivate());
        TrustedKeys root = (p,s,k,n) -> {
            assertEquals(type, p); assertEquals(expectedPosition, n); assertEquals(SCOPE, s);
            return Optional.of(key.getPublic());
        };
        assertEquals(VERIFIED, SignedDocuments.verify(type, signed, root));
        ObjectNode changed = CanonicalJsonSerializer.parseProtocolObject(signed);
        changed.put("timestamp", "2026-11-24T12:30:01.000Z");
        assertEquals(INVALID_SIGNATURE, SignedDocuments.verify(type, bytes(changed.toString()), root));
    }

    static Stream<Consumer<ObjectNode>> invalidRecords() {
        return Stream.of(o -> o.put("unknown", true), o -> o.remove("event"), o -> o.put("schemaVersion", 2),
                o -> o.put("sequence", 0), o -> o.put("sequence", "1"), o -> o.put("sequence", 1.5),
                o -> o.put("sequence", 9007199254740992L), o -> o.put("previousHash", "0".repeat(64)),
                o -> o.put("sequence", 2), o -> o.put("timestamp", "2026-02-29T00:00:00.000Z"),
                o -> o.put("timestamp", "2026-01-01T00:00:00Z"), o -> o.put("id", "1-1-1-1-1"),
                o -> o.put("level", "info"), o -> o.put("organizationId", ""), o -> o.put("event", "é".repeat(65)),
                o -> o.putNull("keyId"), o -> o.putArray("payload"), o -> o.put("hash", "A".repeat(64)),
                o -> o.remove("signature"));
    }

    @ParameterizedTest
    @MethodSource("invalidRecords")
    void rejectsMalformedRecords(Consumer<ObjectNode> mutate) {
        ObjectNode record = signed("first");
        mutate.accept(record);
        assertEquals(INVALID_SCHEMA, SignedDocuments.verify(RECORD, bytes(record.toString()), trust));
    }

    @Test
    void malformedInputAndUnusableStartingHeadsCannotAdvance() {
        assertEquals(INVALID_SCHEMA, SignedDocuments.verify(RECORD, null, trust));
        assertEquals(INVALID_SCHEMA, SignedDocuments.verify(RECORD, new byte[0], trust));
        var renamed = signed("first");
        renamed.set("unexpected", renamed.remove("level"));
        assertEquals(INVALID_SCHEMA, SignedDocuments.verify(RECORD, bytes(renamed.toString()), trust));
        assertThrows(IllegalArgumentException.class, () -> new HashChainValidator.Head(SCOPE, -1, "GENESIS"));
        assertThrows(IllegalArgumentException.class, () -> new HashChainValidator.Head(SCOPE, Long.MAX_VALUE, "0".repeat(64)));
        assertThrows(IllegalArgumentException.class, () -> new HashChainValidator.Head(SCOPE, 0, "0".repeat(64)));
        assertThrows(IllegalArgumentException.class, () -> new HashChainValidator.Head(SCOPE, 2, null));
        assertThrows(IllegalArgumentException.class, () -> new StreamScope(null, "app", "stream"));
        assertThrows(IllegalArgumentException.class, () -> new StreamScope("org", "app", String.valueOf((char) 0xD800)));
    }

    @Test
    void checksManifestPredecessorAndCheckpointType() {
        var manifest = signed("manifest").put("version", 2);
        assertEquals(INVALID_SCHEMA, SignedDocuments.verify(TRUST_MANIFEST, bytes(manifest.toString()), trust));
        assertThrows(IllegalArgumentException.class, () -> SignedDocuments.openManifest(wire("manifest"), trust,
                new StreamScope("other", "payments", "transactions"), 1, vectors.get("manifestDigest").textValue()));
        var wrongType = signed("checkpoint").put("type", "TRUST_MANIFEST");
        assertEquals(INVALID_SCHEMA, SignedDocuments.verify(STREAM_CHECKPOINT, bytes(wrongType.toString()), trust));
        var checkpoint = signed("checkpoint").put("latestSequence", 0);
        assertEquals(INVALID_SCHEMA, SignedDocuments.verify(STREAM_CHECKPOINT, bytes(checkpoint.toString()), trust));
        var grant = (ObjectNode) signed("manifest").path("keys").get(0);
        grant.put("fromSequence", 3).put("throughSequence", 2);
        var inverted = signed("manifest");
        inverted.putArray("keys").add(grant);
        assertEquals(INVALID_SCHEMA, SignedDocuments.verify(TRUST_MANIFEST, bytes(inverted.toString()), trust));
    }

    @Test
    void signingChecksFinalEncodedSizeAndOnlyAcceptsUnsignedInput() {
        assertThrows(IllegalArgumentException.class, () -> SignedDocuments.sign(RECORD, wire("first"), (p,s,k) -> producer));
        var record = body("first");
        int available = 65536 - CanonicalJsonSerializer.encode(record).length - 3;
        ((ObjectNode) record.get("payload")).put("x", "a".repeat(available - 8));
        byte[] nearlyFull = bytes(record.toString());
        assertTrue(nearlyFull.length < 65536);
        assertThrows(IllegalArgumentException.class, () -> SignedDocuments.sign(RECORD, nearlyFull, (p,s,k) -> producer));
        assertEquals(INVALID_SCHEMA, SignedDocuments.verify(RECORD, new byte[65537], trust));
    }

    @Test
    void checksTrustHistoryAndRangeBoundaries() {
        var manifest = body("manifest");
        manifest.put("version", 2).put("previousVersion", 1).put("previousHash", "3".repeat(64));
        ArrayNode keys = (ArrayNode) manifest.get("keys");
        ObjectNode old = (ObjectNode) keys.get(0);
        old.put("throughSequence", 4).put("revoked", true);
        ObjectNode next = old.deepCopy().put("keyId", "producer-2").put("fromSequence", 5).putNull("throughSequence");
        keys.add(next);
        assertDoesNotThrow(() -> SignedDocuments.sign(TRUST_MANIFEST, bytes(manifest.toString()), (p,s,k) -> producer));
        next.put("fromSequence", 4);
        assertThrows(IllegalArgumentException.class, () -> SignedDocuments.sign(TRUST_MANIFEST, bytes(manifest.toString()), (p,s,k) -> producer));
        next.put("fromSequence", 5).put("keyId", "producer-1");
        assertThrows(IllegalArgumentException.class, () -> SignedDocuments.sign(TRUST_MANIFEST, bytes(manifest.toString()), (p,s,k) -> producer));
        next.put("keyId", "producer-2").put("publicKey", "bad");
        assertThrows(IllegalArgumentException.class, () -> SignedDocuments.sign(TRUST_MANIFEST, bytes(manifest.toString()), (p,s,k) -> producer));
    }
}
