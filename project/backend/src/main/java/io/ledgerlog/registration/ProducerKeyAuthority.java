package io.ledgerlog.registration;

import io.ledgerlog.protocol.StreamScope;
import java.security.PublicKey;
import java.util.*;
import org.springframework.context.annotation.Profile;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/** Resolve record-signing keys inside the caller's ingestion or verification transaction. */
@Service
@Profile("api")
public class ProducerKeyAuthority {
    private final JdbcTemplate db;
    private final ProducerCredentials credentials;
    private final StreamKeyLedger registry;
    private final ApplicationRepository applications;

    ProducerKeyAuthority(JdbcTemplate db, ProducerCredentials credentials, StreamKeyLedger registry,
                         ApplicationRepository applications) {
        this.db = db;
        this.credentials = credentials;
        this.registry = registry;
        this.applications = applications;
    }

    @Transactional
    public Optional<PublicKey> forNewRecord(String bearer, UUID stream, StreamScope signedScope, String keyId, long sequence) {
        var access = credentials.authenticate(bearer, stream);
        var scope = new StreamScope(access.organizationId(), access.applicationId(), access.streamId());
        if (!scope.equals(signedScope)) return Optional.empty();
        if (applications.lockForIngestion(access.applicationPk(), access.organizationId()).isEmpty()) return Optional.empty();
        return registry.resolve(registry.lock(stream, scope), keyId, sequence, false);
    }

    @Transactional
    public Optional<PublicKey> forHistoricalRecord(StreamScope scope, String keyId, long sequence) {
        var ids = db.query("""
                select s.id from log_streams s join applications a on a.id=s.application_pk
                where a.organization_id=? and a.application_id=? and s.stream_id=?
                """, (r,n) -> r.getObject(1, UUID.class), scope.organizationId(), scope.applicationId(), scope.streamId());
        if (ids.isEmpty()) return Optional.empty();
        return registry.resolve(registry.lock(ids.getFirst(), scope), keyId, sequence, true);
    }
}
