package io.ledgerlog.sdk;

import com.fasterxml.jackson.databind.JsonNode;
import io.ledgerlog.crypto.CanonicalJsonSerializer;
import java.io.IOException;
import java.net.http.*;
import java.sql.SQLException;
import java.time.*;
import java.time.format.DateTimeFormatter;
import java.util.*;
import java.util.concurrent.ThreadLocalRandom;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;

/** Durable structured logger. A returned event ID means SQLite committed the signed record. */
public final class ProducerLogger implements AutoCloseable {
    public record Status(long assigned, long acknowledged, String halted) {
        public long pending() { return assigned-acknowledged; }
    }
    private final PendingQueue queue;
    private final ProducerConfig config;
    private final HttpClient http;
    private final Thread sender;
    private final Object signal = new Object();
    private volatile boolean closed;
    private volatile Exception senderFailure;

    public ProducerLogger(ProducerConfig config) throws IOException, SQLException {
        this.config = config;
        http = HttpClient.newBuilder().connectTimeout(config.timeout()).followRedirects(HttpClient.Redirect.NEVER).build();
        try { queue = new PendingQueue(config); }
        catch (SQLException | IOException | RuntimeException e) { http.close(); throw e; }
        sender = Thread.ofPlatform().daemon(true).name("ledgerlog-sender").start(this::deliver);
    }

    public UUID trace(String e, Map<String,?> p) throws SQLException { return enqueue("TRACE",e,p); }
    public UUID debug(String e, Map<String,?> p) throws SQLException { return enqueue("DEBUG",e,p); }
    public UUID info(String e, Map<String,?> p) throws SQLException { return enqueue("INFO",e,p); }
    public UUID warn(String e, Map<String,?> p) throws SQLException { return enqueue("WARN",e,p); }
    public UUID error(String e, Map<String,?> p) throws SQLException { return enqueue("ERROR",e,p); }
    public UUID fatal(String e, Map<String,?> p) throws SQLException { return enqueue("FATAL",e,p); }

    private UUID enqueue(String level, String event, Map<String,?> payload) throws SQLException {
        synchronized (signal) {
            checkOpen();
            var id = queue.append(level,event,payload);
            signal.notifyAll();
            return id;
        }
    }

    public Status status() throws SQLException {
        var s = queue.state();
        return new Status(s.assigned(),s.acknowledged(),s.halted());
    }

    /** After correcting credentials or server state, retry the exact pending bytes. */
    public void resumeDelivery() throws SQLException {
        synchronized (signal) { checkOpen(); queue.halt(null); signal.notifyAll(); }
    }

    /** Wait for acknowledgment of all events assigned at entry. Pending bytes survive timeout or close. */
    public boolean flush(Duration timeout) throws SQLException, InterruptedException {
        long deadline = System.nanoTime() + timeout.toNanos();
        synchronized (signal) {
            long target = status().assigned();
            while (true) {
                checkOpen();
                var s = status();
                if (s.acknowledged() >= target) return true;
                if (s.halted()!=null) throw new IllegalStateException(s.halted());
                long remaining = deadline-System.nanoTime();
                if (remaining <= 0) return false;
                java.util.concurrent.TimeUnit.NANOSECONDS.timedWait(signal,remaining);
            }
        }
    }

    private void checkOpen() {
        if (closed) throw new IllegalStateException("Producer is closed");
        if (senderFailure != null) throw new IllegalStateException("Producer sender stopped",senderFailure);
    }

    private void deliver() {
        long backoff = 100;
        try {
            while (!closed) {
                PendingQueue.Pending p;
                synchronized (signal) {
                    for (;;) {
                        if (closed) return;
                        p = queue.state().halted()==null ? queue.next() : null;
                        if (p != null) break;
                        signal.wait();
                    }
                }
                long retryAfter = 0;
                try {
                    var request = HttpRequest.newBuilder(config.endpoint()).timeout(config.timeout())
                            .header("Authorization","Bearer "+config.bearerToken()).header("Content-Type","application/json")
                            .POST(HttpRequest.BodyPublishers.ofByteArray(p.wire())).build();
                    var response = send(request);
                    int code = response.statusCode();
                    if (code == 200 || code == 201) {
                        if (matches(response.body(),p,code)) queue.acknowledge(p);
                        else queue.halt("Ingestion acknowledgment does not match pending record " + p.sequence());
                        changed();
                        backoff = 100;
                        continue;
                    }
                    if (code < 500 && code != 408 && code != 425 && code != 429) {
                        queue.halt("Ingestion halted at sequence " + p.sequence() + " (HTTP " + code + ")");
                        changed();
                        continue;
                    }
                    retryAfter = retryAfterMillis(response.headers().firstValue("Retry-After").orElse(""));
                } catch (IOException transientFailure) {
                    // The server may already have committed. The next attempt uses the stored wire bytes.
                }
                Thread.sleep(Math.max(retryAfter, ThreadLocalRandom.current().nextLong(backoff/2,backoff+1)));
                backoff = Math.min(30000,backoff*2);
            }
        } catch (InterruptedException e) {
            if (!closed) senderFailure = e;
            Thread.currentThread().interrupt();
        } catch (Exception e) { senderFailure = e; }
        finally { changed(); }
    }

    private HttpResponse<byte[]> send(HttpRequest request) throws IOException, InterruptedException {
        var exchange = http.sendAsync(request, info -> info.statusCode()==200 || info.statusCode()==201
                ? new ReceiptBody() : HttpResponse.BodySubscribers.replacing(new byte[0]));
        try {
            return exchange.get(config.timeout().toNanos(), TimeUnit.NANOSECONDS);
        } catch (TimeoutException | ExecutionException e) {
            throw new IOException("Delivery did not complete",e);
        } finally {
            if (!exchange.isDone()) exchange.cancel(true);
        }
    }

    private boolean matches(byte[] bytes, PendingQueue.Pending p, int code) {
        if (bytes.length == 0) return false;
        try {
            JsonNode ack = CanonicalJsonSerializer.parseProtocolObject(bytes);
            return ack != null && p.id().toString().equals(ack.path("recordId").textValue())
                    && config.scope().streamId().equals(ack.path("streamId").textValue())
                    && ack.path("sequence").isIntegralNumber() && ack.path("sequence").canConvertToLong()
                    && ack.path("sequence").longValue()==p.sequence() && p.hash().equals(ack.path("hash").textValue())
                    && (code==201 ? "ACCEPTED" : "DUPLICATE").equals(ack.path("status").textValue());
        } catch (IllegalArgumentException e) { return false; }
    }

    private static long retryAfterMillis(String header) {
        try { return Math.clamp(Long.parseLong(header),0,300)*1000; }
        catch (NumberFormatException ignored) {
            try { return Math.clamp(Duration.between(Instant.now(), ZonedDateTime.parse(header,DateTimeFormatter.RFC_1123_DATE_TIME).toInstant()).toMillis(),0,300000); }
            catch (DateTimeException invalid) { return 0; }
        }
    }
    private void changed() { synchronized (signal) { signal.notifyAll(); } }

    @Override public void close() throws SQLException, IOException {
        synchronized (signal) { closed = true; signal.notifyAll(); }
        sender.interrupt();
        http.shutdownNow();
        boolean interrupted = false;
        while (sender.isAlive()) {
            try { sender.join(); } catch (InterruptedException e) { interrupted = true; }
        }
        try { queue.close(); } finally { if (interrupted) Thread.currentThread().interrupt(); }
    }
}
