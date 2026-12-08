package io.ledgerlog.registration;

import io.ledgerlog.crypto.Sha256Hasher;
import java.nio.charset.StandardCharsets;
import java.security.*;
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
class ProducerCredentials {
    record Metadata(UUID id, List<String> streamIds, boolean revoked) {}
    record Issued(UUID id, List<String> streamIds, String token) {
        @Override public String toString() { return "Issued credential " + id; }
    }
    record Access(UUID credentialId, UUID streamPk, UUID applicationPk, String organizationId, String applicationId, String streamId,
                  long sequence, String headHash) {}
    private record Verifier(String hash, boolean revoked) {}

    private final AdminRegistration admin;
    private final JdbcTemplate db;
    private final SecureRandom random = new SecureRandom();

    private final String credentialLock;

    ProducerCredentials(AdminRegistration admin, JdbcTemplate db,
                        @org.springframework.beans.factory.annotation.Value("${spring.datasource.url}") String url) {
        this.admin = admin;
        this.db = db;
        this.credentialLock = url.startsWith("jdbc:h2:") ? " for update" : " for share";
    }

    public Issued issue(String user, String org, UUID app, List<String> streams) {
        admin.authorize(user, org);
        admin.applicationName(org, app);
        if (streams == null || streams.isEmpty() || new HashSet<>(streams).size() != streams.size())
            throw new ResponseStatusException(BAD_REQUEST, "Supply distinct stream IDs");
        var ids = streams.stream().map(s -> admin.streamPk(app, s)).toList();
        UUID credential = UUID.randomUUID();
        byte[] secret = new byte[32];
        random.nextBytes(secret);
        String token = "llp_" + credential + "." + Base64.getUrlEncoder().withoutPadding().encodeToString(secret);
        db.update("insert into producer_credentials(id,application_pk,verifier) values (?,?,?)",
                credential, app, hash(token));
        for (UUID stream : ids) {
            db.update("insert into credential_streams(credential_id,application_pk,stream_pk) values (?,?,?)",
                    credential, app, stream);
        }
        return new Issued(credential, List.copyOf(streams), token);
    }

    public List<Metadata> list(String user, String org, UUID app) {
        admin.authorize(user, org);
        admin.applicationName(org, app);
        return db.query("""
                select c.id,c.revoked,s.stream_id from producer_credentials c
                join credential_streams cs on cs.credential_id=c.id join log_streams s on s.id=cs.stream_pk
                where c.application_pk=? order by c.id,s.stream_id
                """, rs -> {
            var results = new ArrayList<Metadata>();
            while (rs.next()) {
                UUID id = rs.getObject(1, UUID.class);
                if (results.isEmpty() || !results.getLast().id().equals(id))
                    results.add(new Metadata(id, new ArrayList<>(), rs.getBoolean(2)));
                results.getLast().streamIds().add(rs.getString(3));
            }
            return results;
        }, app);
    }

    public void revoke(String user, String org, UUID app, UUID credential) {
        admin.authorize(user, org);
        admin.applicationName(org, app);
        if (db.update("update producer_credentials set revoked=true where application_pk=? and id=?", app, credential) != 1)
            throw new ResponseStatusException(NOT_FOUND);
    }

    UUID checkToken(String authorization, boolean lock) {
        if (authorization == null || !authorization.regionMatches(true, 0, "Bearer ", 0, 7))
            throw new ResponseStatusException(UNAUTHORIZED);
        String token = authorization.substring(7);
        if (token.length() != 84 || !token.startsWith("llp_") || token.charAt(40) != '.')
            throw new ResponseStatusException(UNAUTHORIZED);
        UUID id;
        try { id = UUID.fromString(token.substring(4,40)); }
        catch (IllegalArgumentException malformed) { throw new ResponseStatusException(UNAUTHORIZED); }
        var verifier = db.query("select verifier,revoked from producer_credentials where id=?" + (lock ? credentialLock : ""),
                (rs,n) -> new Verifier(rs.getString(1), rs.getBoolean(2)), id).stream().findFirst();
        if (verifier.isEmpty() || verifier.get().revoked() || !MessageDigest.isEqual(
                hash(token).getBytes(StandardCharsets.US_ASCII), verifier.get().hash().getBytes(StandardCharsets.US_ASCII)))
            throw new ResponseStatusException(UNAUTHORIZED);
        return id;
    }

    public Access authenticate(String authorization, UUID stream) {
        UUID id = checkToken(authorization, true);
        return db.query("""
                select a.id,a.organization_id,a.application_id,s.stream_id,h.sequence_no,h.head_hash
                from producer_credentials c join credential_streams cs on c.id=cs.credential_id
                join applications a on a.id=c.application_pk join log_streams s on s.id=cs.stream_pk
                join stream_heads h on h.stream_pk=s.id where c.id=? and s.id=? and not c.revoked
                """, (rs,n) -> new Access(id, stream, rs.getObject(1, UUID.class), rs.getString(2),rs.getString(3),rs.getString(4),
                        rs.getLong(5),rs.getString(6)), id, stream).stream().findFirst()
                .orElseThrow(() -> new ResponseStatusException(FORBIDDEN));
    }

    private static String hash(String value) {
        return Sha256Hasher.hash(value.getBytes(StandardCharsets.UTF_8));
    }
}
