package io.ledgerlog.sdk;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.core.json.JsonWriteFeature;
import com.fasterxml.jackson.databind.json.JsonMapper;
import io.ledgerlog.protocol.*;
import java.io.*;
import java.nio.channels.*;
import java.nio.file.*;
import java.sql.*;
import java.time.Instant;
import java.time.format.DateTimeFormatter;
import java.time.format.DateTimeFormatterBuilder;
import java.util.*;

final class PendingQueue implements AutoCloseable {
    record Pending(long sequence, UUID id, String hash, byte[] wire) {}
    record State(long assigned, String hash, long acknowledged, String halted) {}
    private static final ObjectMapper JSON = JsonMapper.builder().disable(JsonWriteFeature.WRITE_NAN_AS_STRINGS).build();
    private static final DateTimeFormatter MILLIS = new DateTimeFormatterBuilder().appendInstant(3).toFormatter();
    private final ProducerConfig config;
    private final Connection connection;
    private final FileChannel owner;

    PendingQueue(ProducerConfig config) throws SQLException, IOException {
        this.config = config;
        Path path = config.database().toAbsolutePath().normalize();
        Files.createDirectories(path.getParent());
        owner = FileChannel.open(path.resolveSibling(path.getFileName()+".lock"), StandardOpenOption.CREATE, StandardOpenOption.WRITE);
        try {
            if (owner.tryLock() == null) throw new IOException("Queue already has a producer");
            connection = DriverManager.getConnection("jdbc:sqlite:" + path);
            try { initialize(); }
            catch (SQLException | RuntimeException e) { connection.close(); throw e; }
        } catch (SQLException | IOException | RuntimeException e) { owner.close(); throw e; }
    }

    private void initialize() throws SQLException {
        try (var sql = connection.createStatement()) {
            sql.execute("pragma synchronous=FULL");
            sql.execute("pragma journal_mode=WAL");
        }
        transaction(() -> {
            try (var sql = connection.createStatement()) {
                sql.execute("""
                        create table if not exists stream_state(singleton integer primary key check(singleton=1),
                        org text not null, app text not null, stream text not null, assigned integer not null,
                        hash text not null, acknowledged integer not null, halted text)
                        """);
                sql.execute("create table if not exists pending(seq integer primary key, id text not null unique, hash text not null, wire blob not null)");
            }
            var scope = config.scope();
            try (var init = connection.prepareStatement("insert or ignore into stream_state values(1,?,?,?,0,'GENESIS',0,null)")) {
                init.setString(1, scope.organizationId()); init.setString(2, scope.applicationId()); init.setString(3, scope.streamId());
                init.executeUpdate();
            }
            try (var sql = connection.createStatement(); var r = sql.executeQuery("""
                    select org,app,stream,assigned,acknowledged,(select count(*) from pending),
                           (select min(seq) from pending),(select max(seq) from pending) from stream_state
                    """)) {
                if (!r.next() || !scope.equals(new StreamScope(r.getString(1),r.getString(2),r.getString(3))))
                    throw new IllegalStateException("Queue belongs to another stream");
                long assigned = r.getLong(4), acknowledged = r.getLong(5), pending = r.getLong(6);
                if (assigned-acknowledged != pending || (pending > 0 && (r.getLong(7)!=acknowledged+1 || r.getLong(8)!=assigned)))
                    throw new IllegalStateException("Queue sequence state is inconsistent");
            }
            return null;
        });
    }

    private interface Work<T> { T run() throws SQLException; }
    private <T> T transaction(Work<T> work) throws SQLException {
        connection.setAutoCommit(false);
        try {
            T result = work.run();
            connection.commit();
            return result;
        } catch (SQLException | RuntimeException | Error e) {
            connection.rollback();
            throw e;
        } finally { connection.setAutoCommit(true); }
    }

    synchronized State state() throws SQLException {
        try (var sql = connection.createStatement(); var r = sql.executeQuery("select assigned,hash,acknowledged,halted from stream_state")) {
            if (!r.next()) throw new SQLException("Missing stream state");
            return new State(r.getLong(1), r.getString(2), r.getLong(3), r.getString(4));
        }
    }

    synchronized UUID append(String level, String event, Map<String,?> payload) throws SQLException {
        Objects.requireNonNull(payload);
        return transaction(() -> {
            var state = state();
            if (state.halted() != null) throw new IllegalStateException(state.halted());
            if (state.assigned()-state.acknowledged() >= config.capacity()) throw new IllegalStateException("Producer queue is full");
            long sequence = state.assigned()+1;
            UUID id = UUID.randomUUID();
            var scope = config.scope();
            var body = JSON.createObjectNode().put("schemaVersion",1).put("id",id.toString())
                    .put("organizationId",scope.organizationId()).put("applicationId",scope.applicationId()).put("streamId",scope.streamId())
                    .put("sequence",sequence).put("timestamp",MILLIS.format(Instant.now())).put("level",level)
                    .put("event",event).put("previousHash",state.hash()).put("keyId",config.keyId());
            body.set("payload", JSON.valueToTree(payload));
            byte[] wire;
            try { wire = SignedDocuments.sign(DocumentType.RECORD, JSON.writeValueAsBytes(body), config.signer()); }
            catch (IOException e) { throw new IllegalArgumentException("Cannot encode record",e); }
            String hash = SignedDocuments.readRecord(wire).hash();
            try (var insert = connection.prepareStatement("insert into pending values(?,?,?,?)");
                 var advance = connection.prepareStatement("update stream_state set assigned=?,hash=? where singleton=1")) {
                insert.setLong(1, sequence); insert.setString(2,id.toString()); insert.setString(3,hash); insert.setBytes(4,wire);
                insert.executeUpdate();
                advance.setLong(1,sequence); advance.setString(2,hash); advance.executeUpdate();
            }
            return id;
        });
    }

    synchronized Pending next() throws SQLException {
        try (var sql = connection.createStatement(); var r = sql.executeQuery("select seq,id,hash,wire from pending order by seq limit 1")) {
            return r.next() ? new Pending(r.getLong(1),UUID.fromString(r.getString(2)),r.getString(3),r.getBytes(4)) : null;
        }
    }

    synchronized void acknowledge(Pending p) throws SQLException {
        transaction(() -> {
            try (var remove = connection.prepareStatement("delete from pending where seq=? and id=?");
                 var advance = connection.prepareStatement("update stream_state set acknowledged=? where acknowledged=?")) {
                remove.setLong(1,p.sequence()); remove.setString(2,p.id().toString());
                advance.setLong(1,p.sequence()); advance.setLong(2,p.sequence()-1);
                if (remove.executeUpdate()!=1 || advance.executeUpdate()!=1) throw new SQLException("Acknowledgment out of order");
            }
            return null;
        });
    }

    synchronized void halt(String reason) throws SQLException {
        try (var sql = connection.prepareStatement("update stream_state set halted=? where singleton=1")) {
            sql.setString(1,reason); sql.executeUpdate();
        }
    }

    @Override public synchronized void close() throws SQLException, IOException {
        try { connection.close(); } finally { owner.close(); }
    }
}
