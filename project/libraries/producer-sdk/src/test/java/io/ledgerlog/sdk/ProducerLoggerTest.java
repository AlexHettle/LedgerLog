package io.ledgerlog.sdk;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.sun.net.httpserver.HttpServer;
import io.ledgerlog.protocol.*;
import java.net.*;
import java.nio.file.*;
import java.security.*;
import java.time.Duration;
import java.util.*;
import java.util.concurrent.atomic.*;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import static org.junit.jupiter.api.Assertions.*;

class ProducerLoggerTest {
    @TempDir Path dir;

    @Test
    void permanentFailureSurvivesRestartAndResumeSendsTheOriginalBytesInOrder() throws Exception {
        var json = new ObjectMapper();
        var pair = KeyPairGenerator.getInstance("Ed25519").generateKeyPair();
        var scope = new StreamScope("local","test","orders");
        var conflict = new AtomicBoolean(true);
        var sent = Collections.synchronizedList(new ArrayList<byte[]>());
        var server = HttpServer.create(new InetSocketAddress("127.0.0.1",0),0);
        server.createContext("/logs", ex -> {
            try (ex) {
                byte[] wire = ex.getRequestBody().readAllBytes();
                sent.add(wire);
                var body = json.readTree(wire);
                int code = conflict.get() ? 409 : 201;
                byte[] ack = json.writeValueAsBytes(Map.of("recordId",body.get("id"),"sequence",body.get("sequence"),
                        "hash",body.get("hash"),"streamId","orders","status","ACCEPTED"));
                ex.sendResponseHeaders(code,ack.length);
                ex.getResponseBody().write(ack);
            }
        });
        server.start();
        try {
            var config = new ProducerConfig(URI.create("http://127.0.0.1:"+server.getAddress().getPort()+"/logs"),scope,"key",
                    (p,s,id)->pair.getPrivate(),"synthetic-token",dir.resolve("orders.sqlite"),8,Duration.ofSeconds(3));
            try (var logger = new ProducerLogger(config)) {
                logger.trace("trace",Map.of());
                assertThrows(IllegalStateException.class,()->logger.flush(Duration.ofSeconds(5)));
                assertEquals(1,logger.status().pending());
                assertThrows(IllegalStateException.class,()->logger.info("blocked",Map.of()));
            }
            conflict.set(false);
            try (var logger = new ProducerLogger(config)) {
                assertNotNull(logger.status().halted());
                logger.resumeDelivery();
                logger.debug("debug",Map.of());
                logger.info("info",Map.of("units",3));
                logger.warn("warn",Map.of());
                logger.error("error",Map.of());
                logger.fatal("fatal",Map.of());
                assertTrue(logger.flush(Duration.ofSeconds(8)));
                assertEquals(6,logger.status().acknowledged());
            }
            assertArrayEquals(sent.get(0),sent.get(1));
            var head = HashChainValidator.Head.genesis(scope);
            for (byte[] wire : sent.subList(1,sent.size())) {
                var step = HashChainValidator.advance(head,wire,(p,s,id,n)->Optional.of(pair.getPublic()));
                assertEquals(VerificationResult.VERIFIED,step.result());
                head = step.head();
            }
            assertEquals(6,head.sequence());
        } finally { server.stop(0); }
    }

    @Test
    void successfulHttpStatusWithTheWrongReceiptKeepsThePendingRecord() throws Exception {
        var server = HttpServer.create(new InetSocketAddress("127.0.0.1",0),0);
        var json = new ObjectMapper();
        server.createContext("/logs", ex -> {
            try (ex) {
                var event = json.readTree(ex.getRequestBody().readAllBytes());
                byte[] wrong = json.writeValueAsBytes(Map.of("recordId",event.get("id"),"streamId","orders","sequence",1,
                        "hash","0".repeat(64),"status","ACCEPTED"));
                ex.sendResponseHeaders(201,wrong.length);
                ex.getResponseBody().write(wrong);
            }
        });
        server.start();
        try {
            var pair = KeyPairGenerator.getInstance("Ed25519").generateKeyPair();
            var config = new ProducerConfig(URI.create("http://127.0.0.1:"+server.getAddress().getPort()+"/logs"),
                    new StreamScope("local","test","orders"),"key",(p,s,k)->pair.getPrivate(),"test",
                    dir.resolve("wrong-ack.sqlite"),2,Duration.ofSeconds(4));
            try (var logger = new ProducerLogger(config)) {
                logger.info("test",Map.of());
                assertThrows(IllegalStateException.class,()->logger.flush(Duration.ofSeconds(5)));
                assertEquals(0,logger.status().acknowledged());
                assertEquals(1,logger.status().pending());
                assertNotNull(logger.status().halted());
            }
        } finally { server.stop(0); }
    }

    @Test
    void capacityAndInvalidPayloadDoNotAdvanceSequence() throws Exception {
        var pair = KeyPairGenerator.getInstance("Ed25519").generateKeyPair();
        var config = new ProducerConfig(URI.create("http://127.0.0.1:1/logs"),new StreamScope("o","a","s"),"key",
                (p,s,id)->pair.getPrivate(),"test",dir.resolve("one.sqlite"),1,Duration.ofMillis(300));
        try (var logger = new ProducerLogger(config)) {
            assertThrows(IllegalArgumentException.class,()->logger.info("bad",Map.of("unsafe",9007199254740992L)));
            assertThrows(IllegalArgumentException.class, () -> logger.info("bad", Map.of("nested", List.of("a\0b"))));
            assertThrows(IllegalArgumentException.class, () -> logger.info("bad", Map.of("nested", List.of(Map.of("a\0b", true)))));
            assertEquals(0, logger.status().assigned());
            assertEquals(0, logger.status().pending());
            logger.info("valid",Map.of());
            assertThrows(IllegalStateException.class,()->logger.info("full",Map.of()));
            assertEquals(1,logger.status().assigned());
            assertFalse(logger.flush(Duration.ofMillis(50)));
        }
        var other = new ProducerConfig(config.endpoint(), new StreamScope("o","a","other"),"key",config.signer(),
                "other",config.database(),1,config.timeout());
        assertThrows(IllegalStateException.class,()->new ProducerLogger(other));
    }
}
