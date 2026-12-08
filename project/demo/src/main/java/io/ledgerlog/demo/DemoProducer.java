package io.ledgerlog.demo;

import io.ledgerlog.crypto.Sha256Hasher;
import io.ledgerlog.protocol.StreamScope;
import io.ledgerlog.sdk.*;
import java.net.URI;
import java.nio.channels.FileChannel;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.security.*;
import java.security.spec.*;
import java.time.Duration;
import java.util.*;

public final class DemoProducer {
    private static final String[] EVENTS = {"PAYMENT_PROCESSED","ORDER_CREATED","INVENTORY_ADJUSTED","REFUND_ISSUED","SHIPMENT_DISPATCHED"};
    private static String env(String name, String fallback) { return System.getenv().getOrDefault(name,fallback); }

    public static void main(String[] args) throws Exception {
        Path dir = Path.of(env("DEMO_STATE","/state"));
        Files.createDirectories(dir);
        Path identity = dir.resolve("producer.keys");
        Path token = dir.resolve("producer.token");
        String command = args.length==0 ? "run" : args[0];
        switch (command) {
            case "init" -> initialize(identity);
            case "token" -> {
                String secret = new String(System.in.readNBytes(256),StandardCharsets.UTF_8).strip();
                if (!secret.matches("llp_[a-f0-9-]{36}\\.[A-Za-z0-9_-]{43}")) throw new IllegalArgumentException("Expected issued producer token on stdin");
                replace(token,secret);
            }
            case "run", "resume" -> run(dir, identity, Files.readString(token).strip(), command.equals("resume"));
            default -> throw new IllegalArgumentException("Use init, token, run or resume");
        }
    }

    private static void replace(Path path, String value) throws Exception {
        Path temp = Files.createTempFile(path.getParent(),".write-",".tmp");
        try {
            Files.writeString(temp,value);
            Files.move(temp,path,StandardCopyOption.ATOMIC_MOVE,StandardCopyOption.REPLACE_EXISTING);
        } finally { Files.deleteIfExists(temp); }
    }

    private static void initialize(Path identity) throws Exception {
        try (var channel = FileChannel.open(identity.resolveSibling("identity.lock"), StandardOpenOption.CREATE,StandardOpenOption.WRITE);
             var lock = channel.lock()) {
            if (Files.notExists(identity)) {
                try (var queues = Files.newDirectoryStream(identity.getParent(),"*.sqlite")) {
                    if (queues.iterator().hasNext()) throw new IllegalStateException("Restore the identity for the existing demo queues");
                }
                var pair = KeyPairGenerator.getInstance("Ed25519").generateKeyPair();
                var encoder = Base64.getEncoder();
                replace(identity,encoder.encodeToString(pair.getPrivate().getEncoded())+"\n"+encoder.encodeToString(pair.getPublic().getEncoded())+"\n");
            }
            System.out.println(Files.readAllLines(identity).get(1));
        }
    }

    private static void run(Path dir, Path identity, String token, boolean resume) throws Exception {
        var signer = KeyFactory.getInstance("Ed25519").generatePrivate(new PKCS8EncodedKeySpec(
                Base64.getDecoder().decode(Files.readAllLines(identity).getFirst())));
        var loggers = new ArrayList<ProducerLogger>();
        String app = env("DEMO_APPLICATION","demo-payments");
        double rate = Double.parseDouble(env("DEMO_RATE","1"));
        long count = Long.parseLong(env("DEMO_EVENTS","0"));
        if (!Double.isFinite(rate) || rate <= 0 || count < 0) throw new IllegalArgumentException("Invalid demo rate or event count");
        try {
            for (String stream : env("DEMO_STREAMS","transactions").split(",",-1)) {
                var scope = new StreamScope(env("DEMO_ORGANIZATION","local"),app,stream.strip());
                String file = Sha256Hasher.hash(scope.streamId().getBytes(StandardCharsets.UTF_8)) + ".sqlite";
                loggers.add(new ProducerLogger(new ProducerConfig(URI.create(env("DEMO_ENDPOINT","http://localhost:8080/api/v1/logs")),
                        scope,env("DEMO_KEY_ID","demo-key-1"),(p,s,id)->signer,token,dir.resolve(file),10000,Duration.ofSeconds(10))));
                if (resume) loggers.getLast().resumeDelivery();
            }
            long emitted = 0;
            int turn = 0;
            var halted = new HashSet<ProducerLogger>();
            while (count==0 || emitted<count) {
                var logger = loggers.get(turn);
                turn = (turn+1)%loggers.size();
                var status = logger.status();
                if (status.halted()!=null) {
                    if (halted.add(logger)) System.err.println(status.halted());
                    if (halted.size()==loggers.size()) throw new IllegalStateException("All demo streams halted");
                } else if (status.pending()<10000) {
                    String event = EVENTS[(int)(emitted%EVENTS.length)];
                    Map<String,Object> payload = new HashMap<>(Map.of("synthetic",true,
                            "reference",UUID.randomUUID().toString(),"units",1+emitted%9));
                    if (event.equals("PAYMENT_PROCESSED")) {
                        payload.put("amount",50000);
                        payload.put("currency","USD");
                    }
                    logger.info(event, payload);
                    emitted++;
                }
                Thread.sleep(Math.max(1,Math.round(1000/rate)));
            }
            for (var logger : loggers) {
                if (!logger.flush(Duration.ofSeconds(30))) throw new IllegalStateException("Delivery pending in persisted demo queue");
            }
        } finally {
            for (var logger : loggers) logger.close();
        }
    }
}
