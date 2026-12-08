package io.ledgerlog.registration;

import io.ledgerlog.crypto.*;
import io.ledgerlog.protocol.*;
import java.time.OffsetDateTime;
import java.util.*;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.context.annotation.Profile;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.*;
import org.springframework.web.server.ResponseStatusException;
import static org.springframework.http.HttpStatus.*;

@Service
@Profile("api")
class IngestionService {
    record Entry(SignedDocuments.Envelope record, UUID id, byte[] canonical) {
        static Entry parse(byte[] wire) {
            try {
                var record = SignedDocuments.readRecord(wire);
                byte[] canonical = record.canonicalBytes();
                if (!Sha256Hasher.hash(canonical).equals(record.hash()))
                    throw new ResponseStatusException(UNPROCESSABLE_ENTITY, "Record hash mismatch");
                return new Entry(record, UUID.fromString(record.body().get("id").textValue()), canonical);
            } catch (IllegalArgumentException e) {
                throw new ResponseStatusException(UNPROCESSABLE_ENTITY, "Invalid signed record");
            }
        }
    }

    record Receipt(UUID recordId, String streamId, long sequence, String hash, String status) {}
    record Batch(int accepted, int duplicates, long sequence, String headHash, List<Receipt> records) {}
    record RecordsCommitted(StreamScope scope, List<Receipt> records) {}
    static class Conflict extends RuntimeException {
        final StreamKeyLedger.Stream boundary;
        Entry competing;
        Conflict(String message, StreamKeyLedger.Stream boundary) { super(message); this.boundary = boundary; }
    }

    private final ProducerCredentials credentials;
    private final ApplicationRepository applications;
    private final StreamKeyLedger ledger;
    private final JdbcTemplate db;
    private final ApplicationEventPublisher events;
    private final String insert;

    IngestionService(ProducerCredentials credentials, ApplicationRepository applications, StreamKeyLedger ledger,
                     JdbcTemplate db, ApplicationEventPublisher events, @Value("${spring.datasource.url}") String url) {
        this.credentials = credentials;
        this.applications = applications;
        this.ledger = ledger;
        this.db = db;
        this.events = events;
        // H2's cast from VARCHAR to JSON would store a quoted string rather than the payload object.
        String payload = url.startsWith("jdbc:h2:") ? "? format json" : "cast(? as jsonb)";
        this.insert = """
                insert into log_records(id, organization_id, application_pk, stream_pk, sequence_no, canonical_bytes,
                    signature, record_hash, previous_hash, key_id, source_time, level, event, payload)
                values (?,?,?,?,?,?,?,?,?,?,?,?,?,%s)
                """.formatted(payload);
    }

    @Transactional
    public Batch commit(String bearer, List<Entry> entries) {
        StreamScope scope = entries.getFirst().record().scope();
        UUID stream = db.query("""
                select s.id from log_streams s join applications a on a.id=s.application_pk
                where a.organization_id=? and a.application_id=? and s.stream_id=?
                """, (r,n) -> r.getObject(1, UUID.class), scope.organizationId(), scope.applicationId(), scope.streamId())
                .stream().findFirst().orElseThrow(() -> new ResponseStatusException(FORBIDDEN));
        var access = credentials.authenticate(bearer, stream);
        if (applications.lockForIngestion(access.applicationPk(), scope.organizationId()).isEmpty())
            throw new ResponseStatusException(FORBIDDEN, "Application is disabled");
        var boundary = ledger.lock(stream, scope);
        var history = ledger.history(boundary);
        history.requireActivated();
        long head = boundary.head();
        String headHash = boundary.headHash();
        var receipts = new ArrayList<Receipt>();
        var additions = new ArrayList<Receipt>();
        var inserts = new ArrayList<Object[]>();
        for (Entry entry : entries) {
            var record = entry.record();
            if (!scope.equals(record.scope())) throw new ResponseStatusException(BAD_REQUEST, "Batch must contain one stream");
            String previous = record.body().get("previousHash").textValue();
            if (!receipts.isEmpty()) {
                var prior = receipts.getLast();
                if (record.position() != prior.sequence()+1 || !previous.equals(prior.hash()))
                    throw new Conflict("Batch records must form a contiguous chain", boundary);
            }
            boolean historical = record.position() <= head;
            if (!historical && (record.position() != head+1 || !previous.equals(headHash)))
                throw new Conflict("Unexpected sequence or previous hash", boundary);
            if (historical && !identical(stream, entry)) {
                var conflict=new Conflict("Committed record differs or is missing",boundary);
                // Record an incident only for an authenticated signature and an occupied committed position.
                if (record.position()<=boundary.head() && StreamKeyLedger.resolve(history.last(),record.keyId(),record.position(),true)
                        .filter(key->Ed25519.verify(entry.canonical(),record.signature(),key)).isPresent() &&
                        Boolean.TRUE.equals(db.queryForObject("select exists(select 1 from log_records where stream_pk=? and sequence_no=?)",
                                Boolean.class,stream,record.position()))) conflict.competing=entry;
                throw conflict;
            }
            var publicKey = StreamKeyLedger.resolve(history.last(), record.keyId(), record.position(), historical)
                    .orElseThrow(() -> new ResponseStatusException(UNPROCESSABLE_ENTITY, "Unauthorized signing key"));
            if (!Ed25519.verify(entry.canonical(), record.signature(), publicKey))
                throw new ResponseStatusException(UNPROCESSABLE_ENTITY, "Invalid signature");
            var receipt = new Receipt(entry.id(), scope.streamId(), record.position(), record.hash(),
                    historical ? "DUPLICATE" : "ACCEPTED");
            if (!historical) {
                var body = record.body();
                inserts.add(new Object[]{entry.id(), scope.organizationId(), access.applicationPk(), stream, record.position(),
                        entry.canonical(), Base64.getDecoder().decode(record.signature()), record.hash(), previous,
                        record.keyId(), OffsetDateTime.parse(body.get("timestamp").textValue()), body.get("level").textValue(),
                        body.get("event").textValue(), body.get("payload").toString()});
                head = record.position();
                headHash = record.hash();
                additions.add(receipt);
            }
            receipts.add(receipt);
        }
        if (!additions.isEmpty()) {
            if (inserts.size() == 1) db.update(insert, inserts.getFirst());
            else db.batchUpdate(insert, inserts);
            db.update("update stream_heads set sequence_no=?,head_hash=? where stream_pk=?", head, headHash, stream);
            var committed = new RecordsCommitted(scope, List.copyOf(additions));
            TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
                @Override public void afterCommit() { events.publishEvent(committed); }
            });
        }
        return new Batch(additions.size(), receipts.size()-additions.size(), head, headHash, List.copyOf(receipts));
    }

    private boolean identical(UUID stream, Entry entry) {
        var record = entry.record();
        return db.query("""
                select id,canonical_bytes,record_hash,signature from log_records where stream_pk=? and sequence_no=?
                """, (r,n) -> entry.id().equals(r.getObject(1, UUID.class)) && Arrays.equals(entry.canonical(), r.getBytes(2))
                        && record.hash().equals(r.getString(3))
                        && record.signature().equals(Base64.getEncoder().encodeToString(r.getBytes(4))),
                stream, record.position()).stream().findFirst().orElse(false);
    }
}
