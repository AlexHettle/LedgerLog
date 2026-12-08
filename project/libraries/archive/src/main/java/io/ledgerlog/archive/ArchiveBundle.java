package io.ledgerlog.archive;

import com.fasterxml.jackson.databind.node.JsonNodeFactory;
import com.fasterxml.jackson.databind.node.ObjectNode;
import io.ledgerlog.crypto.CanonicalJsonSerializer;
import io.ledgerlog.crypto.Ed25519;
import io.ledgerlog.crypto.Sha256Hasher;
import io.ledgerlog.protocol.*;

import java.io.*;
import java.security.PublicKey;
import java.time.LocalDateTime;
import java.util.*;
import java.util.zip.*;

/** Version 1 portable segment. The receipt and public control keys must come from independent custody. */
public final class ArchiveBundle {
    public static final int RECORD_BYTES = 8 * 1024 * 1024;
    public static final int CONTROL_BYTES = 1024 * 1024;
    public static final int ZIP_BYTES = RECORD_BYTES + 2 * CONTROL_BYTES;
    private ArchiveBundle() {}

    public record Keys(String registryKeyId, PublicKey registryKey, String checkpointKeyId, PublicKey checkpointKey) {
        public Keys {
            require(!registryKey.equals(checkpointKey), "Control keys must be independent");
        }
        public static Keys read(ObjectNode json) {
            return new Keys(json.required("registryKeyId").asText(), Ed25519.decodePublicKey(json.required("registryKey").asText()),
                    json.required("checkpointKeyId").asText(), Ed25519.decodePublicKey(json.required("checkpointKey").asText()));
        }
    }

    public record Range(StreamScope scope, long first, long last, long registryVersion, String registryDigest) {
        public Range {
            require(first >= 1 && last >= first && last <= CanonicalJsonSerializer.MAX_SAFE_INTEGER, "Invalid segment range");
            require(registryVersion >= 1 && registryVersion <= CanonicalJsonSerializer.MAX_SAFE_INTEGER
                    && registryDigest != null && registryDigest.matches("[0-9a-f]{64}"), "Invalid registry reference");
        }
        ObjectNode manifest(byte[] records, com.fasterxml.jackson.databind.JsonNode startCheckpoint, ObjectNode endCheckpoint) {
            var json = JsonNodeFactory.instance.objectNode();
            if (startCheckpoint.isNull()) json.putNull("startCheckpointSha256");
            else json.put("startCheckpointSha256",Sha256Hasher.hash(CanonicalJsonSerializer.encode((ObjectNode)startCheckpoint)));
            json.put("endCheckpointSha256",Sha256Hasher.hash(CanonicalJsonSerializer.encode(endCheckpoint)));
            return json.put("format", "ledgerlog-archive-v1").put("organizationId", scope.organizationId())
                    .put("applicationId", scope.applicationId()).put("streamId", scope.streamId())
                    .put("firstSequence", first).put("lastSequence", last).put("registryVersion", registryVersion)
                    .put("registryDigest", registryDigest).put("recordsSha256", Sha256Hasher.hash(records));
        }
    }

    public record Verified(Range range, HashChainValidator.Head head, String recordsSha256) {}

    public static byte[] pack(Range range, byte[] registry, byte[] records,
                              com.fasterxml.jackson.databind.JsonNode startCheckpoint, ObjectNode endCheckpoint) throws IOException {
        require(records.length <= RECORD_BYTES && registry.length <= CONTROL_BYTES, "Segment size limit exceeded");
        var bytes = new ByteArrayOutputStream();
        try (var zip = new ZipOutputStream(bytes)) {
            entry(zip, "manifest.json", CanonicalJsonSerializer.encode(range.manifest(records,startCheckpoint,endCheckpoint)));
            entry(zip, "registry.json", registry);
            entry(zip, "records.ndjson", records);
        }
        return bytes.toByteArray();
    }

    private static void entry(ZipOutputStream zip, String name, byte[] data) throws IOException {
        var entry = new ZipEntry(name);
        entry.setTimeLocal(LocalDateTime.of(2000,1,1,0,0));
        zip.putNextEntry(entry);
        zip.write(data);
        zip.closeEntry();
    }

    private static byte[] readEntry(ZipInputStream zip, String name, int limit) throws IOException {
        var entry = zip.getNextEntry();
        require(entry != null && name.equals(entry.getName()), "Missing or unexpected ZIP member, expected " + name);
        byte[] data = zip.readNBytes(limit + 1);
        require(data.length <= limit, "Oversized ZIP member");
        zip.closeEntry();
        return data;
    }

    public static Verified verify(byte[] zipBytes, Keys keys, ObjectNode receipt) throws IOException {
        require("ledgerlog-receipt-v1".equals(receipt.required("format").textValue()), "Unsupported receipt format");
        require(zipBytes.length <= ZIP_BYTES && Sha256Hasher.hash(zipBytes).equals(receipt.required("archiveSha256").textValue()),
                "Archive SHA-256 disagrees with independent receipt");
        var scope = new StreamScope(receipt.required("organizationId").asText(), receipt.required("applicationId").asText(),
                receipt.required("streamId").asText());
        var range = new Range(scope, integer(receipt,"firstSequence"), integer(receipt,"lastSequence"),
                integer(receipt,"registryVersion"), receipt.required("registryDigest").textValue());
        var start = HashChainValidator.Head.genesis(scope);
        if (range.first() > 1) start = checkpoint(keys, scope, receipt.required("startCheckpoint"), range.first()-1);
        else require(receipt.required("startCheckpoint").isNull(), "Unexpected genesis checkpoint");
        var end = checkpoint(keys, scope, receipt.required("endCheckpoint"), range.last());
        try (var zip = new ZipInputStream(new ByteArrayInputStream(zipBytes))) {
            byte[] manifest = readEntry(zip, "manifest.json", CONTROL_BYTES);
            byte[] registry = readEntry(zip, "registry.json", CONTROL_BYTES);
            byte[] records = readEntry(zip, "records.ndjson", RECORD_BYTES);
            require(zip.getNextEntry() == null, "Unexpected bundled material");
            var expected=range.manifest(records,receipt.required("startCheckpoint"),(ObjectNode)receipt.required("endCheckpoint"));
            require(Arrays.equals(manifest, CanonicalJsonSerializer.encode(expected)), "Segment manifest mismatch");
            var trust = SignedDocuments.openManifest(registry,
                    (t,s,k,n) -> Optional.ofNullable(keys.registryKeyId().equals(k) ? keys.registryKey() : null),
                    scope, range.registryVersion(), range.registryDigest());
            var grants = new HashMap<String,TrustManifest.Grant>();
            for (var grant : trust.keys()) {
                require(!grant.publicKey().equals(keys.registryKey()) && !grant.publicKey().equals(keys.checkpointKey()), "Control key used as producer");
                grants.put(grant.keyId(), grant);
            }
            TrustedKeys producers = (type,s,id,seq) -> Optional.ofNullable(grants.get(id))
                    .filter(g -> seq >= g.fromSequence() && (g.throughSequence() == null || seq <= g.throughSequence()))
                    .map(TrustManifest.Grant::publicKey);
            var head = start;
            int offset = 0;
            for (int i=0; i<records.length; i++) {
                require(i-offset <= 65536, "Oversized signed record");
                if (records[i] != '\n') continue;
                var step = HashChainValidator.advance(head, Arrays.copyOfRange(records, offset, i), producers);
                require(step.result() == VerificationResult.VERIFIED, "Sequence " + (head.sequence()+1) + " failed: " + step.result());
                head = step.head();
                offset = i+1;
            }
            require(offset == records.length && head.equals(end), "Segment does not reach the trusted checkpoint");
            return new Verified(range, head, Sha256Hasher.hash(records));
        }
    }

    private static HashChainValidator.Head checkpoint(Keys keys, StreamScope scope, com.fasterxml.jackson.databind.JsonNode value, long seq) {
        require(value instanceof ObjectNode, "Missing signed checkpoint");
        var doc = (ObjectNode)value;
        var result = SignedDocuments.verify(DocumentType.STREAM_CHECKPOINT, CanonicalJsonSerializer.encode(doc),
                (t,s,k,n) -> Optional.ofNullable(s.equals(scope) && n == seq && k.equals(keys.checkpointKeyId()) ? keys.checkpointKey() : null));
        require(result == VerificationResult.VERIFIED, "Invalid independently supplied checkpoint");
        return new HashChainValidator.Head(scope, seq, doc.required("latestHash").asText());
    }

    private static void require(boolean valid, String message) {
        if (!valid) throw new IllegalArgumentException(message);
    }

    private static long integer(ObjectNode node,String field) {
        var value=node.required(field);
        require(value.isIntegralNumber() && value.canConvertToLong(), "Expected integer " + field);
        return value.longValue();
    }
}
