package io.ledgerlog.archive;

import com.fasterxml.jackson.databind.node.ObjectNode;
import io.ledgerlog.crypto.*;
import io.ledgerlog.protocol.StreamScope;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import java.io.*;
import java.nio.file.*;
import java.util.Arrays;
import static org.junit.jupiter.api.Assertions.*;

class ArchiveBundleTest {
    private final ObjectNode vectors;
    ArchiveBundleTest() throws IOException {
        try (var file=getClass().getResourceAsStream("/vectors/v1.json")) {
            vectors=CanonicalJsonSerializer.parseProtocolObject(file.readAllBytes());
        }
    }
    ObjectNode signed(String name) { return (ObjectNode)vectors.required(name).required("signed").deepCopy(); }
    ObjectNode keys() {
        var publicKeys=vectors.required("publicKeys");
        return vectors.objectNode().put("registryKeyId","registry-1").put("registryKey",publicKeys.required("registry").asText())
                .put("checkpointKeyId","checkpoint-1").put("checkpointKey",publicKeys.required("checkpoint").asText());
    }
    ArchiveBundle.Range range() {return new ArchiveBundle.Range(new StreamScope("org-001","payments","transactions"),
            1,2,1,vectors.required("manifestDigest").asText());}
    byte[] rows(ObjectNode... records) {
        var out=new ByteArrayOutputStream();
        for (var row:records) {out.writeBytes(CanonicalJsonSerializer.encode(row)); out.write('\n');}
        return out.toByteArray();
    }
    byte[] bundle(ObjectNode registry,byte[] records) throws IOException {
        return ArchiveBundle.pack(range(), CanonicalJsonSerializer.encode(registry),records,
                com.fasterxml.jackson.databind.node.NullNode.instance,signed("checkpoint"));
    }
    ObjectNode receipt(byte[] bytes) {
        var r=range().manifest(new byte[0],com.fasterxml.jackson.databind.node.NullNode.instance,signed("checkpoint"))
                .put("format","ledgerlog-receipt-v1");
        r.putNull("startCheckpoint").set("endCheckpoint",signed("checkpoint"));
        return r.put("archiveSha256",Sha256Hasher.hash(bytes));
    }
    @Test void deterministicExportAndOfflineCli(@TempDir Path dir) throws IOException {
        byte[] bytes=bundle(signed("manifest"),rows(signed("first"),signed("next")));
        assertArrayEquals(bytes,bundle(signed("manifest"),rows(signed("first"),signed("next"))));
        Path archive=Files.write(dir.resolve("segment.zip"),bytes);
        Path trust=Files.write(dir.resolve("keys.json"),CanonicalJsonSerializer.encode(keys()));
        Path checkpoints=Files.write(dir.resolve("receipt.json"),CanonicalJsonSerializer.encode(receipt(bytes)));
        String[] args={"verify","--archive",archive.toString(),"--trusted-keys",trust.toString(),"--checkpoints",checkpoints.toString()};
        assertEquals(0,ArchiveCli.run(args,System.out,System.err));
        assertEquals(2,ArchiveCli.run(Arrays.copyOf(args,5),System.out,System.err));
        bytes[40]^=1;
        Files.write(archive,bytes);
        assertEquals(1,ArchiveCli.run(args,System.out,System.err));
        Files.delete(archive);
        assertEquals(1,ArchiveCli.run(args,System.out,System.err));
    }
    @Test void missingReorderedAndForgedRecordsFailEvenWithNewContainerDigest() throws IOException {
        var changed=signed("first");
        ((ObjectNode)changed.get("payload")).put("amount",1);
        for (byte[] records:new byte[][] {rows(signed("first")),rows(signed("next"),signed("first")),rows(changed,signed("next"))}) {
            byte[] bytes=bundle(signed("manifest"),records);
            assertThrows(IllegalArgumentException.class,()->ArchiveBundle.verify(bytes,ArchiveBundle.Keys.read(keys()),receipt(bytes)));
        }
    }
    @Test void substitutedRegistryAndWrongCheckpointFailIndependently() throws IOException {
        var registry=signed("manifest");
        ((ObjectNode)registry.required("keys").get(0)).put("publicKey",keys().get("registryKey").asText());
        var bytes=bundle(registry,rows(signed("first"),signed("next")));
        assertThrows(IllegalArgumentException.class,()->ArchiveBundle.verify(bytes,ArchiveBundle.Keys.read(keys()),receipt(bytes)));
        var original=bundle(signed("manifest"),rows(signed("first"),signed("next")));
        var wrong=receipt(original);
        ((ObjectNode)wrong.get("endCheckpoint")).put("latestSequence",3);
        assertThrows(IllegalArgumentException.class,()->ArchiveBundle.verify(original,ArchiveBundle.Keys.read(keys()),wrong));
        var fractional=receipt(original).put("lastSequence",2.5);
        assertThrows(IllegalArgumentException.class,()->ArchiveBundle.verify(original,ArchiveBundle.Keys.read(keys()),fractional));
    }
}
