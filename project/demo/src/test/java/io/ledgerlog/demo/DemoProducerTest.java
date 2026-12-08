package io.ledgerlog.demo;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.sun.net.httpserver.HttpServer;
import io.ledgerlog.crypto.Ed25519;
import io.ledgerlog.protocol.*;
import java.net.*;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.util.*;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import static org.junit.jupiter.api.Assertions.*;

class DemoProducerTest {
    @TempDir Path state;

    private String run(String command, String input, String endpoint, int count) throws Exception {
        String java = Path.of(System.getProperty("java.home"),"bin","java").toString();
        var builder = new ProcessBuilder(java,"-cp",System.getProperty("surefire.test.class.path"),
                DemoProducer.class.getName(),command);
        builder.environment().putAll(Map.of("DEMO_STATE",state.toString(),"DEMO_ENDPOINT",endpoint,
                "DEMO_STREAMS","payments,orders","DEMO_RATE","100","DEMO_EVENTS",Integer.toString(count),
                "DEMO_ORGANIZATION","local","DEMO_APPLICATION","demo-payments","DEMO_KEY_ID","demo-key-1"));
        builder.redirectError(state.resolve("stderr.log").toFile());
        var child = builder.start();
        try {
            try (var stdin = child.getOutputStream()) { stdin.write(input.getBytes(StandardCharsets.UTF_8)); }
            assertTrue(child.waitFor(30,TimeUnit.SECONDS));
            assertEquals(0,child.exitValue(),()-> {
                try { return Files.readString(state.resolve("stderr.log")); } catch (Exception e) { return e.toString(); }
            });
            return new String(child.getInputStream().readAllBytes(),StandardCharsets.UTF_8).strip();
        } finally { if (child.isAlive()) child.destroyForcibly(); }
    }

    @Test
    void demoRetainsItsKeyAndContinuesBothVerifiedStreamsAcrossProcesses() throws Exception {
        var server = HttpServer.create(new InetSocketAddress("127.0.0.1",0),0);
        String endpoint = "http://127.0.0.1:"+server.getAddress().getPort()+"/api/v1/logs";
        var key = run("init","",endpoint,0);
        assertEquals(key,run("init","",endpoint,0));
        var publicKey = Ed25519.decodePublicKey(key);
        String token = "llp_"+UUID.randomUUID()+"."+"A".repeat(43);
        run("token",token,endpoint,0);
        var heads = new java.util.concurrent.ConcurrentHashMap<String,HashChainValidator.Head>();
        var events = java.util.concurrent.ConcurrentHashMap.<String>newKeySet();
        var json = new ObjectMapper();
        server.createContext("/api/v1/logs", ex -> {
            try (ex) {
                byte[] wire = ex.getRequestBody().readAllBytes();
                var record = SignedDocuments.readRecord(wire);
                var scope = record.scope();
                var head = heads.getOrDefault(scope.streamId(),HashChainValidator.Head.genesis(scope));
                var step = HashChainValidator.advance(head,wire,(t,s,k,n)->Optional.of(publicKey));
                if (!("Bearer "+token).equals(ex.getRequestHeaders().getFirst("Authorization")) || step.result()!=VerificationResult.VERIFIED) {
                    ex.sendResponseHeaders(422,-1);
                    return;
                }
                heads.put(scope.streamId(),step.head());
                events.add(record.body().get("event").textValue());
                byte[] ack = json.writeValueAsBytes(Map.of("recordId",record.body().get("id"),"streamId",scope.streamId(),
                        "sequence",record.position(),"hash",record.hash(),"status","ACCEPTED"));
                ex.sendResponseHeaders(201,ack.length);
                ex.getResponseBody().write(ack);
            }
        });
        server.start();
        try {
            run("run","",endpoint,6);
            run("run","",endpoint,2);
            assertEquals(4,heads.get("payments").sequence());
            assertEquals(4,heads.get("orders").sequence());
            assertEquals(Set.of("PAYMENT_PROCESSED","ORDER_CREATED","INVENTORY_ADJUSTED","REFUND_ISSUED","SHIPMENT_DISPATCHED"),events);
        } finally { server.stop(0); }
    }
}
