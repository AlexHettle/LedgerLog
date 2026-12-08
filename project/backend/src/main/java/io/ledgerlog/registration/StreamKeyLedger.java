package io.ledgerlog.registration;

import io.ledgerlog.crypto.CanonicalJsonSerializer;
import io.ledgerlog.crypto.Ed25519;
import io.ledgerlog.protocol.StreamScope;
import java.security.PublicKey;
import java.util.*;
import org.springframework.context.annotation.Profile;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;
import org.springframework.web.server.ResponseStatusException;
import static io.ledgerlog.registration.RegistryDocuments.*;
import static org.springframework.http.HttpStatus.*;

/** Called inside a transaction holding the stream head lock. Signed snapshots are authoritative. */
@Component
@Profile({"api","worker"})
class StreamKeyLedger {
    record Stream(UUID pk, StreamScope scope, long head, String headHash) {}
    record History(List<Revision> revisions, int committed) {
        Revision last() { return revisions.getLast(); }
        Revision revision(long version) {
            if (version < 0 || version >= revisions.size()) throw new ResponseStatusException(CONFLICT, "Unexpected registry version");
            return revisions.get((int)version);
        }
        void requireActivated() { if (last().version() != committed) throw unavailable(); }
    }
    private record First(String id, String key, long start, long version, String digest) {}
    private record Reference(long version, String digest, Integer rangeCount) {}
    private final JdbcTemplate db;
    private final RegistryDocuments documents;

    StreamKeyLedger(JdbcTemplate db, RegistryDocuments documents) { this.db = db; this.documents = documents; }

    Stream lock(UUID pk, StreamScope scope) {
        return db.queryForObject("select sequence_no,head_hash from stream_heads where stream_pk=? for update",
                (r,n) -> new Stream(pk, scope, r.getLong(1), r.getString(2)), pk);
    }

    History history(Stream stream) {
        return history(stream,true);
    }

    History retainedHistory(StreamScope scope) {
        long count=documents.store.latestVersion(scope);
        var revisions=new ArrayList<Revision>();
        revisions.add(GENESIS);
        for (long version=1;version<=count;version++) revisions.add(documents.read(scope,revisions.getLast()));
        return new History(revisions,Math.toIntExact(count));
    }

    History history(Stream stream, boolean backfill) {
        return history(stream,backfill,()->{});
    }

    History history(Stream stream, boolean backfill,Runnable keepLease) {
        var first = db.query("select key_id,public_key,from_sequence,manifest_version,manifest_digest from producer_keys where stream_pk=?",
                (r,n) -> new First(r.getString(1),r.getString(2),r.getLong(3),r.getLong(4),r.getString(5)), stream.pk());
        var refs = db.query("select version_no,manifest_digest,range_count from registry_updates where stream_pk=? order by version_no",
                (r,n) -> new Reference(r.getLong(1), r.getString(2), r.getObject(3, Integer.class)), stream.pk());
        if (first.size() > 1 || (first.isEmpty() && !refs.isEmpty())) throw unavailable();
        int committed = first.size() + refs.size();
        long latest = documents.store.latestVersion(stream.scope());
        if (latest < committed || latest > (long) committed+1) throw unavailable();
        var revisions = new ArrayList<Revision>();
        revisions.add(GENESIS);
        for (int i=1; i<=latest; i++) {
            keepLease.run();
            var revision = documents.read(stream.scope(), revisions.getLast());
            if (i == 1 && !first.isEmpty()) {
                var row = first.getFirst();
                var grant = revision.keys().getFirst();
                if (row.start()!=1 || row.version()!=1 || !row.id().equals(grant.keyId()) ||
                        !row.key().equals(grant.publicKey()) || !row.digest().equals(revision.digest())) throw unavailable();
            } else if (i > 1 && i <= committed) {
                var ref = refs.get(i-2);
                if (ref.version()!=i || !ref.digest().equals(revision.digest())) throw unavailable();
                checkRanges(stream.pk(), revision, ref.rangeCount(),backfill);
            }
            revisions.add(revision);
        }
        return new History(revisions, committed);
    }

    AdminRegistration.RegisteredKey first(Stream stream, String keyId, String encoded) {
        documents.validateProducer(encoded);
        History h = history(stream);
        var grant = new Grant(keyId, encoded, 1, null, false);
        if (h.committed() >= 1) {
            h.requireActivated();
            var first = h.revision(1);
            if (!first.keys().equals(List.of(grant))) throw conflict();
            return new AdminRegistration.RegisteredKey(AdminRegistration.view(grant, first), false);
        }
        if (stream.head()!=0) throw conflict();
        Revision revision = retain(stream, h, GENESIS, List.of(grant));
        db.update("""
                insert into producer_keys(stream_pk,key_id,public_key,from_sequence,manifest_version,manifest_digest)
                values (?,?,?,1,1,?)
                """, stream.pk(), keyId, encoded, revision.digest());
        return new AdminRegistration.RegisteredKey(AdminRegistration.view(grant, revision), true);
    }

    Revision change(Stream stream, long expectedVersion, long expectedHead, String keyId, String encoded, boolean revoke) {
        History h = history(stream);
        if (expectedVersion < 1 || expectedVersion > h.committed() || expectedHead < 0 ||
                expectedHead > CanonicalJsonSerializer.MAX_SAFE_INTEGER || h.last().version() > expectedVersion+1) throw conflict();
        Revision base = h.revision(expectedVersion);
        if (expectedVersion == h.committed() && stream.head() != expectedHead) throw conflict();
        List<Grant> desired = new ArrayList<>(base.keys());
        if (revoke) {
            int index = -1;
            for (int i=0; i<desired.size(); i++) if (desired.get(i).keyId().equals(keyId)) index = i;
            if (index < 0) throw new ResponseStatusException(NOT_FOUND, "Unknown current grant");
            Grant old = desired.get(index);
            if (old.revoked()) {
                if (h.committed()!=expectedVersion) throw conflict();
                h.requireActivated();
                return base;
            }
            close(desired, index, expectedHead, true);
        } else {
            documents.validateProducer(encoded);
            if (expectedHead == CanonicalJsonSerializer.MAX_SAFE_INTEGER) throw conflict();
            for (var revision : h.revisions()) {
                if (revision.version() > expectedVersion) break;
                if (revision.keys().stream().anyMatch(g -> g.keyId().equals(keyId) || g.publicKey().equals(encoded)))
                    throw new ResponseStatusException(CONFLICT, "Key ID and public key must be fresh for this stream");
            }
            if (!desired.isEmpty() && desired.getLast().throughSequence()==null)
                close(desired, desired.size()-1, expectedHead, false);
            desired.add(new Grant(keyId, encoded, expectedHead+1, null, false));
        }

        Revision next = retain(stream, h, base, desired);
        if (h.committed() == expectedVersion) {
            db.update("insert into registry_updates(stream_pk,version_no,manifest_digest,range_count) values (?,?,?,?)",
                    stream.pk(), next.version(), next.digest(), next.keys().size());
            insertRanges(stream.pk(), next);
        }
        return next;
    }

    private void checkRanges(UUID stream, Revision revision, Integer count,boolean backfill) {
        if (count != null && count != revision.keys().size()) throw unavailable();
        var rows = db.query("""
                select key_id,public_key,from_sequence,through_sequence,revoked from registry_key_ranges
                where stream_pk=? and version_no=? order by from_sequence
                """, (r,n) -> new Grant(r.getString(1), r.getString(2), r.getLong(3),
                        r.getObject(4, Long.class), r.getBoolean(5)), stream, revision.version());
        if (rows.equals(revision.keys())) return;
        // A V3 installation has only the verified digest. Populate its index under the stream lock.
        if (count == null && rows.isEmpty()) {
            if (backfill) insertRanges(stream, revision);
        }
        else throw unavailable();
    }

    private void insertRanges(UUID stream, Revision revision) {
        for (Grant grant : revision.keys()) {
            db.update("""
                    insert into registry_key_ranges
                    (stream_pk,version_no,key_id,public_key,from_sequence,through_sequence,revoked) values (?,?,?,?,?,?,?)
                    """, stream, revision.version(), grant.keyId(), grant.publicKey(),
                    grant.fromSequence(), grant.throughSequence(), grant.revoked());
        }
    }

    private static void close(List<Grant> keys, int index, long head, boolean revoke) {
        Grant old = keys.get(index);
        if (old.throughSequence() != null) {
            keys.set(index, new Grant(old.keyId(), old.publicKey(), old.fromSequence(), old.throughSequence(), revoke));
        } else if (head == old.fromSequence()-1) {
            // A key replaced before its first event has no representable nonempty v1 range.
            keys.remove(index);
        } else {
            if (head < old.fromSequence()) throw conflict();
            keys.set(index, new Grant(old.keyId(), old.publicKey(), old.fromSequence(), head, revoke));
        }
    }

    private Revision retain(Stream stream, History h, Revision base, List<Grant> desired) {
        Revision next = h.last().version() == base.version()
                ? documents.publish(stream.scope(), base, desired) : h.revision(base.version()+1);
        if (!next.keys().equals(desired)) throw conflict();
        return next;
    }

    Optional<PublicKey> resolve(Stream stream, String id, long sequence, boolean historical) {
        var h = history(stream);
        h.requireActivated();
        if (!historical && sequence != stream.head()+1) return Optional.empty();
        return resolve(h.last(), id, sequence, historical);
    }

    static Optional<PublicKey> resolve(Revision revision, String id, long sequence, boolean historical) {
        return revision.keys().stream().filter(g -> g.keyId().equals(id) && sequence >= g.fromSequence()
                && sequence <= CanonicalJsonSerializer.MAX_SAFE_INTEGER
                && (g.throughSequence()==null || sequence <= g.throughSequence())
                && (historical || (!g.revoked() && g.throughSequence()==null)))
                .map(g -> Ed25519.decodePublicKey(g.publicKey())).findFirst();
    }

    private static ResponseStatusException conflict() {
        return new ResponseStatusException(CONFLICT, "Registration, revision or stream boundary conflicts");
    }
}
