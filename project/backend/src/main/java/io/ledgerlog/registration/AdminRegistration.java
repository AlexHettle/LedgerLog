package io.ledgerlog.registration;

import io.ledgerlog.protocol.StreamScope;
import java.nio.charset.StandardCharsets;
import java.util.*;
import org.springframework.context.annotation.Profile;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.server.ResponseStatusException;
import static org.springframework.http.HttpStatus.*;

@Service
@Profile("api")
@Transactional
class AdminRegistration {
    record Application(UUID id, String applicationId, boolean enabled) {}
    record LogStream(UUID id, String streamId, long sequence, String headHash) {}
    record ProducerKey(String keyId, String publicKey, long fromSequence, Long throughSequence, boolean revoked, long manifestVersion, String manifestDigest) {}
    record RegisteredKey(ProducerKey key, boolean created) {}

    private final JdbcTemplate db;
    private final StreamKeyLedger registry;
    private final ApplicationRepository applications;
    AdminRegistration(JdbcTemplate db, StreamKeyLedger registry, ApplicationRepository applications) {
        this.db = db;
        this.registry = registry;
        this.applications = applications;
    }

    void authorize(String user, String org) {
        int granted = db.queryForObject("""
                select count(*) from organization_members where username=? and organization_id=? and member_role='ADMIN'
                """, Integer.class, user, org);
        if (granted != 1) throw new ResponseStatusException(FORBIDDEN);
    }

    private static String id(String value) {
        if (value == null || value.isBlank() || value.indexOf(0) >= 0 || !StandardCharsets.UTF_8.newEncoder().canEncode(value)
                || value.getBytes(StandardCharsets.UTF_8).length > 128)
            throw new ResponseStatusException(BAD_REQUEST, "Invalid identifier");
        return value;
    }

    public Application createApplication(String user, String org, String name) {
        authorize(user, org);
        var app = new Application(UUID.randomUUID(), id(name), true);
        db.update("insert into applications(id,organization_id,application_id) values (?,?,?)", app.id(), org, app.applicationId());
        return app;
    }

    public List<Application> applications(String user, String org) {
        authorize(user, org);
        return applications.findByOrganizationIdOrderByApplicationId(org).stream().map(RegisteredApplication::view).toList();
    }

    public Application application(String user, String org, UUID id) {
        authorize(user, org);
        return findApplication(org, id);
    }

    public Application setEnabled(String user, String org, UUID id, Boolean enabled) {
        authorize(user, org);
        if (enabled == null) throw new ResponseStatusException(BAD_REQUEST, "Supply enabled");
        if (applications.setEnabled(org, id, enabled) != 1) throw new ResponseStatusException(NOT_FOUND);
        return findApplication(org, id);
    }

    private Application findApplication(String org, UUID id) {
        return applications.findByOrganizationIdAndId(org, id).map(RegisteredApplication::view)
                .orElseThrow(() -> new ResponseStatusException(NOT_FOUND));
    }

    String applicationName(String org, UUID app) {
        return findApplication(org, app).applicationId();
    }

    public LogStream createStream(String user, String org, UUID app, String name) {
        authorize(user, org);
        applicationName(org, app);
        var stream = new LogStream(UUID.randomUUID(), id(name), 0, "GENESIS");
        db.update("insert into log_streams(id,application_pk,stream_id) values (?,?,?)", stream.id(), app, stream.streamId());
        db.update("insert into stream_heads(stream_pk) values (?)", stream.id());
        return stream;
    }

    public List<LogStream> streams(String user, String org, UUID app) {
        authorize(user, org);
        applicationName(org, app);
        return db.query("""
                select s.id,s.stream_id,h.sequence_no,h.head_hash from log_streams s join stream_heads h on h.stream_pk=s.id
                where s.application_pk=? order by s.stream_id
                """, (rs,n) -> new LogStream(rs.getObject(1, UUID.class), rs.getString(2), rs.getLong(3), rs.getString(4)), app);
    }

    UUID streamPk(UUID app, String name) {
        return db.query("select id from log_streams where application_pk=? and stream_id=?",
                (rs,n) -> rs.getObject(1, UUID.class), app, id(name)).stream().findFirst()
                .orElseThrow(() -> new ResponseStatusException(NOT_FOUND));
    }

    private StreamKeyLedger.Stream locked(String user, String org, UUID app, String name) {
        authorize(user, org);
        var scope = new StreamScope(org, applicationName(org, app), id(name));
        return registry.lock(streamPk(app, name), scope);
    }

    public RegisteredKey firstKey(String user, String org, UUID app, String streamId, String keyId, String publicKey) {
        return registry.first(locked(user, org, app, streamId), id(keyId), publicKey);
    }

    public List<ProducerKey> keys(String user, String org, UUID app, String streamId) {
        var revision = revision(user, org, app, streamId, null);
        return revision.keys().stream().map(g -> view(g, revision)).toList();
    }

    public RegistryDocuments.Revision revision(String user, String org, UUID app, String streamId, Long version) {
        var history = registry.history(locked(user, org, app, streamId));
        history.requireActivated();
        if (version == null) return history.last();
        if (version < 1 || version > history.committed()) throw new ResponseStatusException(NOT_FOUND);
        return history.revision(version);
    }

    public RegistryDocuments.Revision rotate(String user, String org, UUID app, String streamId, String keyId,
                                             String publicKey, long expectedVersion, long head) {
        return registry.change(locked(user, org, app, streamId), expectedVersion, head, id(keyId), publicKey, false);
    }

    public RegistryDocuments.Revision revoke(String user, String org, UUID app, String streamId, String keyId,
                                             long expectedVersion, long head) {
        return registry.change(locked(user, org, app, streamId), expectedVersion, head, id(keyId), null, true);
    }

    static ProducerKey view(RegistryDocuments.Grant g, RegistryDocuments.Revision r) {
        return new ProducerKey(g.keyId(), g.publicKey(), g.fromSequence(), g.throughSequence(), g.revoked(), r.version(), r.digest());
    }
}
