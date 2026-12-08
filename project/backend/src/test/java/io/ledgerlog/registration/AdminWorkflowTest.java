package io.ledgerlog.registration;

import com.fasterxml.jackson.databind.*;
import io.ledgerlog.crypto.Sha256Hasher;
import io.ledgerlog.protocol.StreamScope;
import io.ledgerlog.protocol.DocumentType;
import io.ledgerlog.protocol.SignedDocuments;
import io.ledgerlog.protocol.VerificationResult;
import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.*;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.*;
import org.springframework.context.annotation.*;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.mock.web.MockHttpSession;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.test.context.*;
import org.springframework.test.web.servlet.*;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.web.server.ResponseStatusException;

import java.nio.file.*;
import java.security.*;
import java.util.*;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicBoolean;
import javax.sql.DataSource;
import static org.junit.jupiter.api.Assertions.*;
import static org.springframework.http.HttpStatus.SERVICE_UNAVAILABLE;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT, properties = {
        "spring.datasource.url=jdbc:h2:mem:adminflows;MODE=PostgreSQL;DB_CLOSE_DELAY=-1",
        "spring.datasource.username=sa", "spring.datasource.password=", "storage.secret-key=synthetic-test-secret"
})
@AutoConfigureMockMvc
@Import(AdminWorkflowTest.StorageForTests.class)
@ActiveProfiles({"api","verification-test"})
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class AdminWorkflowTest extends VerificationContract {
    @TempDir static Path temp;
    private static final String BASE = "/api/v1/applications";
    private static final String PASSWORD = "workflow-test-password";
    @Autowired MockMvc mvc;
    @Autowired JdbcTemplate db;
    @Autowired DataSource source;
    @Autowired ObjectMapper json;
    @Autowired PasswordEncoder passwords;
    @Autowired TransactionTemplate tx;
    @Autowired MemoryStore store;
    @Autowired AdminRegistration registrations;
    @Autowired RegistryDocuments documents;
    private final UUID legacyApp = UUID.randomUUID();
    private final UUID legacyStream = UUID.randomUUID();

    @DynamicPropertySource
    static void properties(DynamicPropertyRegistry props) throws Exception {
        // Spring may create the application context before JUnit injects the test directory.
        Path dir = Files.createTempDirectory("ledgerlog-test-registry-");
        Path file = dir.resolve("identity");
        Path pin = dir.resolve("registry.spki");
        RegistryIdentity.initialize(file, pin);
        dir.toFile().deleteOnExit();
        file.toFile().deleteOnExit();
        pin.toFile().deleteOnExit();
        props.add("registry.identity-file", file::toString);
        props.add("registry.root-file", pin::toString);
        RegistryIdentity.initialize(dir.resolve("checkpoint.keys"),dir.resolve("checkpoint.spki"));
        Files.createDirectory(dir.resolve("witness"));
        props.add("checkpoint.identity-file",()->dir.resolve("checkpoint.keys").toString());
        props.add("checkpoint.root-file",()->dir.resolve("checkpoint.spki").toString());
        props.add("checkpoint.witness-dir",()->dir.resolve("witness").toString());
        props.add("verification.batch-size",()->"1");
    }

    static class MemoryStore implements RegistryStore {
        final Map<StreamScope, byte[]> objects = new ConcurrentHashMap<>();
        final Map<StreamScope, Map<Long, byte[]>> later = new ConcurrentHashMap<>();
        final AtomicBoolean interruptWrite = new AtomicBoolean();
        public long latestVersion(StreamScope scope) {
            return later.getOrDefault(scope, Map.of()).keySet().stream().mapToLong(Long::longValue).max()
                    .orElse(objects.containsKey(scope) ? 1 : 0);
        }
        public Optional<byte[]> read(StreamScope scope, long version) {
            return Optional.ofNullable(version==1 ? objects.get(scope) : later.getOrDefault(scope, Map.of()).get(version));
        }
        public void create(StreamScope scope, long version, byte[] bytes) {
            if (version==1) objects.putIfAbsent(scope, bytes);
            else later.computeIfAbsent(scope, unused -> new ConcurrentHashMap<>()).putIfAbsent(version, bytes);
            if (interruptWrite.getAndSet(false)) throw new ResponseStatusException(SERVICE_UNAVAILABLE);
        }
    }

    @Autowired ProducerKeyAuthority authority;

    @Test
    void verificationControlsEnforceRolesAndPreserveEvidenceDuringInvestigation() throws Exception {
        var p=producer();
        assertEquals(201,submit(p,record(p,1,"GENESIS")).code());
        var browser=login("admin"); var reader=login("reader");
        String jobs="/api/v1/verification/jobs", integrity="/api/v1/streams/"+p.pk()+"/integrity";
        var request=Map.of("streamId",p.pk(),"kind","FULL");
        assertEquals("NOT_VERIFIED",send(reader,"local",get(integrity),null,200).required("outcome").asText());
        send(reader,"local",post(jobs),request,403); send(browser,"other",post(jobs),request,404);
        var id=UUID.fromString(send(browser,"local",post(jobs),request,202).required("id").asText());
        var claimed=queue.claim("cancel-fixture").orElseThrow(); assertEquals(id,claimed.id());
        send(browser,"other",get(jobs+"/"+id),null,404);
        send(browser,"local",post(jobs+"/"+id+"/cancel"),null,204);
        assertThrows(VerificationJobs.LostLease.class,()->queue.heartbeat(claimed,1));
        assertEquals("CANCELLED",send(reader,"local",get(jobs+"/"+id),null,200).required("state").asText());
        db.update("update log_records set level='WARN' where stream_pk=?",p.pk());
        assertEquals("PROJECTION_MISMATCH",run(p,VerificationJobs.Kind.FULL).get("outcome"));
        var v=db.queryForObject("select id from integrity_violations where scope_key=?",UUID.class,VerificationScope.key(p.scope()));
        String uri="/api/v1/violations/"+v;
        var change=Map.of("status","ACKNOWLEDGED","note","Checking the source projection");
        send(reader,"local",patch(uri),change,403); send(browser,"other",get(uri),null,404);
        var incident=send(browser,"local",patch(uri),change,200);
        assertEquals("ACKNOWLEDGED",incident.required("status").asText());
        assertEquals("admin",incident.required("history").required(0).required("username").asText());
        assertTrue(incident.required("clearedMs").isNull());
        assertEquals("PROJECTION_MISMATCH",send(reader,"local",get(integrity),null,200).required("outcome").asText());
        send(browser,"local",get(jobs).param("limit","501"),null,400);
    }

    private String credentials(Fixture f) { return f.keys().replace("/keys", "/credentials"); }

    private UUID streamId(Fixture f) throws Exception {
        return UUID.fromString(send(f.admin(), "local", get(f.streams()), null, 200).get(0).get("id").asText());
    }

    private JsonNode issue(Fixture f) throws Exception {
        return send(f.admin(), "local", post(credentials(f)), Map.of("streamIds", List.of("payments")), 201);
    }

    private Map<String,Object> rotation(String keyId, long version, long head) throws Exception {
        Map<String,Object> input = new HashMap<>(key());
        input.put("keyId", keyId);
        input.put("expectedVersion", version);
        input.put("expectedHead", head);
        return input;
    }

    @Test
    void credentialsRevealSecretOnceAndAuthorizeOnlyTheirAssignedStreams() throws Exception {
        var f = fixture();
        UUID allowed = streamId(f);
        var spare = send(f.admin(), "local", post(f.streams()), Map.of("streamId","spare"), 201);
        var issued = issue(f);
        String token = issued.required("token").asText();
        String bearer = "Bearer " + token;
        var id = UUID.fromString(issued.required("id").asText());
        String stored = db.queryForObject("select verifier from producer_credentials where id=?", String.class, id);
        assertEquals(Sha256Hasher.hash(token.getBytes(java.nio.charset.StandardCharsets.UTF_8)), stored);
        var list = send(f.admin(), "local", get(credentials(f)), null, 200);
        assertEquals(issued.required("streamIds"), list.get(0).required("streamIds"));
        assertFalse(list.get(0).has("token"));
        assertFalse(list.get(0).has("verifier"));
        String head = "/api/v1/streams/" + allowed + "/head";
        mvc.perform(get(head).header("Authorization", bearer)).andExpect(status().isOk());
        mvc.perform(get(head).session(f.admin().session())).andExpect(status().isUnauthorized());
        mvc.perform(get(head).header("Authorization", bearer.substring(0, bearer.length()-1) + (bearer.endsWith("a") ? "b" : "a")))
                .andExpect(status().isUnauthorized());
        mvc.perform(get("/api/v1/streams/"+spare.get("id").asText()+"/head").header("Authorization",bearer)).andExpect(status().isForbidden());
        mvc.perform(get(BASE).header("Authorization",bearer).header("X-Organization-Id","local")).andExpect(status().isUnauthorized());
        send(f.admin(),"local",post(credentials(f)),Map.of("streamIds", List.of("payments","missing")),404);
        assertEquals(1, send(f.admin(),"local",get(credentials(f)),null,200).size());
        send(login("reader"),"local",post(credentials(f)),Map.of("streamIds",List.of("payments")),403);
        String revoke = credentials(f)+"/"+id+"/revoke";
        send(f.admin(),"other",post(revoke),null,404);
        send(f.admin(),"local",post(revoke),null,204);
        send(f.admin(),"local",post(revoke),null,204);
        assertTrue(send(f.admin(),"local",get(credentials(f)),null,200).get(0).required("revoked").asBoolean());
        mvc.perform(get(head).header("Authorization",bearer)).andExpect(status().isUnauthorized());
    }

    @Test
    void rotationAndRevocationSeparateNewRecordAuthorityFromHistoricalVerification() throws Exception {
        var f = fixture();
        var pk = streamId(f);
        String bearer = "Bearer " + issue(f).required("token").asText();
        var first = key();
        send(f.admin(), "local", post(f.keys()), first, 201);
        assertTrue(authority.forNewRecord(bearer,pk,f.scope(),"producer-1",1).isPresent());
        assertTrue(authority.forNewRecord(bearer,pk,new StreamScope("other",f.app(),"payments"),"producer-1",1).isEmpty());
        // Seed only this fixture's committed boundary.
        db.update("update stream_heads set sequence_no=3,head_hash=? where stream_pk=?", "a".repeat(64),pk);
        var rotate = rotation("producer-2",1,3);
        var pair = KeyPairGenerator.getInstance("Ed25519").generateKeyPair();
        rotate.put("publicKey", Base64.getEncoder().encodeToString(pair.getPublic().getEncoded()));
        var second = send(f.admin(),"local",post(f.keys()),rotate,200);
        assertEquals(4,second.required("fromSequence").asLong());
        assertEquals(2,second.required("manifestVersion").asLong());
        assertEquals(second,send(f.admin(),"local",post(f.keys()),rotate,200));
        assertTrue(authority.forHistoricalRecord(f.scope(),"producer-1",3).isPresent());
        assertTrue(authority.forHistoricalRecord(f.scope(),"producer-1",4).isEmpty());
        assertTrue(authority.forNewRecord(bearer,pk,f.scope(),"producer-1",4).isEmpty());
        assertTrue(authority.forNewRecord(bearer,pk,f.scope(),"producer-2",4).isPresent());
        var keys = send(f.admin(),"local",get(f.keys()).param("streamId","payments"),null,200);
        assertEquals(3,keys.get(0).required("throughSequence").asLong());
        var record = json.createObjectNode().put("schemaVersion", 1).put("id", UUID.randomUUID().toString())
                .put("organizationId", "local").put("applicationId", f.app()).put("streamId", "payments")
                .put("sequence", 4).put("timestamp", "2026-11-28T12:00:00.000Z").put("level", "INFO")
                .put("event", "payment").put("previousHash", "a".repeat(64)).put("keyId", "producer-2");
        record.putObject("payload");
        byte[] signed = SignedDocuments.sign(DocumentType.RECORD, json.writeValueAsBytes(record), (p,s,id) -> pair.getPrivate());
        assertEquals(VerificationResult.VERIFIED, SignedDocuments.verify(DocumentType.RECORD, signed,
                (p,s,id,n) -> authority.forNewRecord(bearer, pk, s, id, n)));
        db.update("update stream_heads set sequence_no=4,head_hash=? where stream_pk=?", json.readTree(signed).required("hash").asText(), pk);
        var boundary = Map.of("streamId","payments","expectedVersion",2,"expectedHead",4);
        var revoke = f.keys()+"/producer-2/revoke";
        var revoked = send(f.admin(),"local",post(revoke),boundary,200);
        assertEquals(3,revoked.required("version").asLong());
        assertEquals(revoked,send(f.admin(),"local",post(revoke),boundary,200));
        assertTrue(revoked.required("keys").get(1).required("revoked").asBoolean());
        assertEquals(VerificationResult.VERIFIED, SignedDocuments.verify(DocumentType.RECORD, signed,
                (p,s,id,n) -> authority.forHistoricalRecord(s, id, n)));
        assertTrue(authority.forHistoricalRecord(f.scope(),"producer-2",4).isPresent());
        assertTrue(authority.forHistoricalRecord(f.scope(),"producer-2",5).isEmpty());
        assertTrue(authority.forNewRecord(bearer,pk,f.scope(),"producer-2",5).isEmpty());
        var resumed = send(f.admin(),"local",post(f.keys()),rotation("producer-3",3,4),200);
        assertEquals(5,resumed.required("fromSequence").asLong());
        assertTrue(authority.forNewRecord(bearer,pk,f.scope(),"producer-3",5).isPresent());
        // Revoking a retired key flags its existing historical range.
        var retired = send(f.admin(),"local",post(f.keys()+"/producer-1/revoke"),
                Map.of("streamId","payments","expectedVersion",4,"expectedHead",4),200);
        assertEquals(3,retired.required("keys").get(0).required("throughSequence").asLong());
        assertTrue(authority.forHistoricalRecord(f.scope(),"producer-1",3).isPresent());
    }

    @Test
    void competingRotationsActivateExactlyOneSuccessor() throws Exception {
        var f = fixture();
        send(f.admin(), "local", post(f.keys()), key(), 201);
        var app = db.queryForObject("select id from applications where application_id=?", UUID.class, f.app());
        var start = new java.util.concurrent.CountDownLatch(1);
        try (var pool = java.util.concurrent.Executors.newVirtualThreadPerTaskExecutor()) {
            var futures = List.of(rotation("a/1", 1, 0), rotation("b/2", 1, 0)).stream()
                    .map(candidate -> pool.submit(() -> {
                        start.await();
                        try {
                            registrations.rotate("admin", "local", app, "payments", (String) candidate.get("keyId"),
                                    (String) candidate.get("publicKey"), 1, 0);
                            return 200;
                        } catch (ResponseStatusException e) {
                            return e.getStatusCode().value();
                        }
                    })).toList();
            start.countDown();
            var statuses = new ArrayList<Integer>();
            for (var future : futures) statuses.add(future.get(10, java.util.concurrent.TimeUnit.SECONDS));
            assertEquals(Set.of(200, 409), new HashSet<>(statuses));
        }
        var active = send(f.admin(), "local", get(f.keys()).param("streamId","payments"), null, 200);
        assertEquals(1, active.size());
        var revoked = send(f.admin(), "local", post(f.keys()+"/revoke").param("keyId", active.get(0).required("keyId").asText()),
                Map.of("streamId","payments","expectedVersion",2,"expectedHead",0), 200);
        assertEquals(3, revoked.required("version").asLong());
        assertTrue(revoked.required("keys").isEmpty());
    }

    @Test
    void interruptedRotationFailsClosedAndOnlyTheExactTransitionCanRecover() throws Exception {
        var f = fixture();
        var first = key();
        send(f.admin(),"local",post(f.keys()),first,201);
        var rotate = rotation("k2",1,0);
        store.interruptWrite.set(true);
        send(f.admin(),"local",post(f.keys()),rotate,503);
        send(f.admin(),"local",get(f.keys()).param("streamId","payments"),null,503);
        send(f.admin(),"local",post(f.keys()),rotation("other",1,0),409);
        byte[] object = store.later.get(f.scope()).get(2L).clone();
        send(f.admin(),"local",post(f.keys()),rotate,200);
        assertArrayEquals(object,store.later.get(f.scope()).get(2L));
        String registry = f.keys().replace("/keys","/key-registry");
        var prior = send(f.admin(),"local",get(registry).param("streamId","payments").param("version","1"),null,200);
        assertEquals(first.get("publicKey"),prior.required("keys").get(0).required("publicKey").asText());
        assertTrue(authority.forHistoricalRecord(f.scope(),"producer-1",1).isEmpty());
        send(f.admin(),"local",post(f.keys()),rotation("producer-1",2,0),409);
        var reused = rotation("another",2,0);
        reused.put("publicKey",first.get("publicKey"));
        send(f.admin(),"local",post(f.keys()),reused,409);
        send(f.admin(),"local",post(f.keys()),rotation("another",2,1),409);
        send(f.admin(),"other",post(f.keys()),rotation("another",2,0),404);
        send(login("reader"),"local",post(f.keys()+"/k2/revoke"),Map.of("streamId","payments","expectedVersion",2,"expectedHead",0),403);
        var boundary = Map.of("streamId","payments","expectedVersion",2,"expectedHead",0);
        store.interruptWrite.set(true);
        send(f.admin(),"local",post(f.keys()+"/k2/revoke"),boundary,503);
        send(f.admin(),"local",post(f.keys()+"/k2/revoke"),boundary,200);
        var latest = send(f.admin(),"local",get(registry).param("streamId","payments"),null,200);
        assertEquals(3,latest.required("version").asLong());
        assertTrue(latest.required("keys").isEmpty());
        store.later.get(f.scope()).remove(2L);
        send(f.admin(),"local",get(registry).param("streamId","payments"),null,503);
    }

    @TestConfiguration
    static class StorageForTests {
        @Bean @Primary MemoryStore memoryRegistry() { return new MemoryStore(); }
        @Bean MemoryCheckpoints memoryCheckpoints(MemoryStore registry) { return new MemoryCheckpoints(registry); }
    }

    @BeforeAll
    void initialize() throws Exception {
        String vendor = prepareDatabase();
        var migrations = Flyway.configure().dataSource(source)
                .locations("classpath:db/migration", "classpath:db/vendor/" + vendor);
        migrations.target("3").load().migrate();
        var bootstrap = new LocalAdminBootstrap(db, passwords, temp.resolve("bootstrap-identity"), temp.resolve("pin"), PASSWORD);
        tx.executeWithoutResult(ignored -> {
            try { bootstrap.run(null); } catch (Exception e) { throw new IllegalStateException(e); }
        });
        // Exercise an upgrade with real signed history that predates the relational range index.
        var scope = new StreamScope("local", "legacy-app", "payments");
        var first = new RegistryDocuments.Grant("legacy-1", key().get("publicKey"), 1, null, false);
        var next = new RegistryDocuments.Grant("legacy-2", key().get("publicKey"), 1, null, false);
        var v1 = documents.publish(scope, RegistryDocuments.GENESIS, List.of(first));
        var v2 = documents.publish(scope, v1, List.of(next));
        db.update("insert into applications(id,organization_id,application_id) values (?,'local','legacy-app')", legacyApp);
        db.update("insert into log_streams values (?,?,'payments')", legacyStream, legacyApp);
        db.update("insert into stream_heads(stream_pk) values (?)", legacyStream);
        db.update("insert into producer_keys values (?,?,?,1,1,?)", legacyStream, first.keyId(), first.publicKey(), v1.digest());
        db.update("insert into registry_updates values (?,2,?)", legacyStream, v2.digest());
        migrations.target("latest").load().migrate();
        initializeWitness();
        String hash = db.queryForObject("select password_hash from ledger_users where username='admin'", String.class);
        new LocalAdminBootstrap(db, passwords, temp.resolve("bootstrap-identity"), temp.resolve("pin"), "unrelated-new-secret").run(null);
        assertTrue(passwords.matches(PASSWORD, hash));
        assertEquals(hash, db.queryForObject("select password_hash from ledger_users where username='admin'", String.class));
        db.update("insert into organizations(id) values ('other')");
        db.update("insert into ledger_users values ('reader',?)", passwords.encode(PASSWORD));
        db.update("insert into organization_members values ('other','admin','ADMIN')");
        db.update("insert into organization_members values ('local','reader','VIEWER')");
    }

    record Browser(MockHttpSession session, String header, String token) {}
    String prepareDatabase() {
        db.execute("CREATE ROLE ledgerlog_app");
        // V1 uses PostgreSQL column-clause ordering. Preserve its deployed Flyway checksum.
        db.execute("create table foundation(singleton boolean default true primary key check(singleton), installation_id uuid default gen_random_uuid() not null)");
        db.execute("insert into foundation default values");
        Flyway.configure().dataSource(source).load().baseline();
        return "h2";
    }

    private Browser csrf(MockHttpSession session) throws Exception {
        var request = get("/api/v1/auth/csrf");
        if (session != null) request.session(session);
        var result = mvc.perform(request).andExpect(status().isOk()).andReturn();
        var token = json.readTree(result.getResponse().getContentAsByteArray());
        return new Browser((MockHttpSession) result.getRequest().getSession(), token.get("headerName").asText(), token.get("token").asText());
    }

    Browser login(String name) throws Exception {
        Browser b = csrf(null);
        var result = mvc.perform(post("/api/v1/auth/login").session(b.session()).header(b.header(), b.token())
                .param("username", name).param("password", PASSWORD)).andExpect(status().isNoContent()).andReturn();
        return csrf((MockHttpSession) result.getRequest().getSession());
    }

    JsonNode send(Browser b, String org, MockHttpServletRequestBuilder req, Object body, int expected) throws Exception {
        req.session(b.session()).header(b.header(), b.token()).header("X-Organization-Id", org);
        if (body != null) req.contentType("application/json").content(json.writeValueAsBytes(body));
        var result = mvc.perform(req).andExpect(status().is(expected)).andReturn();
        return json.readTree(result.getResponse().getContentAsByteArray());
    }

    private record Fixture(Browser admin, String app, String streams, String keys, StreamScope scope) {}
    private Fixture fixture() throws Exception {
        var admin = login("admin");
        String app = UUID.randomUUID().toString();
        String id = send(admin, "local", post(BASE), Map.of("applicationId", app), 201).get("id").asText();
        String streams = BASE + "/" + id + "/streams";
        var stream = send(admin, "local", post(streams), Map.of("streamId","payments"), 201);
        assertEquals(0, stream.get("sequence").longValue());
        assertEquals("GENESIS", stream.get("headHash").asText());
        return new Fixture(admin, app, streams, BASE + "/" + id + "/keys", new StreamScope("local",app,"payments"));
    }

    private Map<String,String> key() throws Exception {
        var pair = KeyPairGenerator.getInstance("Ed25519").generateKeyPair();
        return Map.of("streamId","payments","keyId","producer-1","publicKey",
                Base64.getEncoder().encodeToString(pair.getPublic().getEncoded()));
    }

    @Test
    void migratedApplicationsKeepTheirIdentityAndSignedHistory() throws Exception {
        var admin = login("admin");
        String path = BASE + "/" + legacyApp;
        var app = send(admin, "local", get(path), null, 200);
        assertTrue(app.required("enabled").asBoolean());
        assertEquals("legacy-app", app.required("applicationId").asText());
        var registry = send(admin, "local", get(path + "/key-registry").param("streamId","payments"), null, 200);
        assertEquals(2, registry.required("version").asLong());
        var grant = registry.required("keys").get(0);
        assertEquals("legacy-2", grant.required("keyId").asText());
        assertEquals(grant.required("publicKey").asText(), db.queryForObject("""
                select public_key from registry_key_ranges where stream_pk=? and version_no=2
                """, String.class, legacyStream));
        assertEquals(registry, send(admin, "local", get(path + "/key-registry").param("streamId","payments"), null, 200));
    }

    @Test
    void disablingAnApplicationStopsNewRecordAuthorizationAndRetainsHistoricalTrust() throws Exception {
        var f = fixture();
        String path = f.streams().substring(0, f.streams().lastIndexOf('/'));
        UUID stream = streamId(f);
        String bearer = "Bearer " + issue(f).required("token").asText();
        send(f.admin(), "local", post(f.keys()), key(), 201);
        assertTrue(authority.forNewRecord(bearer, stream, f.scope(), "producer-1", 1).isPresent());
        send(f.admin(), "other", patch(path), Map.of("enabled", false), 404);
        send(login("reader"), "local", patch(path), Map.of("enabled", false), 403);
        var malformed = send(f.admin(), "local", patch(path), Map.of(), 400);
        assertEquals("BAD_REQUEST", malformed.required("code").asText());
        assertFalse(malformed.required("message").asText().isBlank());
        UUID.fromString(malformed.required("requestId").asText());
        mvc.perform(patch(path).session(f.admin().session()).header("X-Organization-Id", "local")
                .contentType("application/json").content("{\"enabled\":false}")).andExpect(status().isForbidden());
        var disabled = send(f.admin(), "local", patch(path), Map.of("enabled", false), 200);
        assertFalse(disabled.required("enabled").asBoolean());
        assertEquals(disabled, send(f.admin(), "local", get(path), null, 200));
        assertTrue(authority.forNewRecord(bearer, stream, f.scope(), "producer-1", 1).isEmpty());
        assertTrue(authority.forHistoricalRecord(f.scope(), "producer-1", 1).isPresent());
        mvc.perform(get("/api/v1/streams/" + stream + "/head").header("Authorization", bearer)).andExpect(status().isOk());
        send(f.admin(), "local", patch(path), Map.of("enabled", true), 200);
        assertTrue(authority.forNewRecord(bearer, stream, f.scope(), "producer-1", 1).isPresent());
    }

    @Test
    void rangeIndexMustAgreeWithTheSignedRegistry() throws Exception {
        var f = fixture();
        var stream = streamId(f);
        send(f.admin(), "local", post(f.keys()), key(), 201);
        send(f.admin(), "local", post(f.keys()), rotation("replacement", 1, 0), 200);
        assertEquals(1, db.update("update registry_key_ranges set revoked=true where stream_pk=?", stream));
        send(f.admin(), "local", get(f.keys()).param("streamId","payments"), null, 503);
    }

    @Test
    void recordStorageEnforcesScopedOwnershipSequenceAndEvidenceConstraints() throws Exception {
        var f = fixture();
        UUID app = db.queryForObject("select id from applications where application_id=?", UUID.class, f.app());
        UUID stream = streamId(f);
        // Use the actual producer signing library and retain the bytes it signed.
        var pair = KeyPairGenerator.getInstance("Ed25519").generateKeyPair();
        UUID id = UUID.randomUUID();
        var record = json.createObjectNode().put("schemaVersion", 1).put("id", id.toString())
                .put("organizationId", "local").put("applicationId", f.app()).put("streamId", "payments")
                .put("sequence", 1).put("timestamp", "2026-11-28T12:00:00.000Z").put("level", "INFO")
                .put("event", "payment").put("previousHash", "GENESIS").put("keyId", "producer-1");
        record.putObject("payload");
        var bytes = io.ledgerlog.crypto.CanonicalJsonSerializer.encode(record);
        var signed = json.readTree(SignedDocuments.sign(DocumentType.RECORD, bytes, (p,s,k) -> pair.getPrivate()));
        String insert = """
                insert into log_records(id,organization_id,application_pk,stream_pk,sequence_no,canonical_bytes,
                    signature,record_hash,previous_hash,key_id,source_time,level,event,payload)
                values (?,?,?,?,?,?,?,?,?,'producer-1',timestamp with time zone '2026-11-28 12:00:00+00','INFO','payment',json '{}')
                """;
        byte[] signature = Base64.getDecoder().decode(signed.required("signature").asText());
        String hash = signed.required("hash").asText();
        db.update(insert, id, "local", app, stream, 1, bytes, signature, hash, "GENESIS");
        assertArrayEquals(bytes, db.queryForObject("select canonical_bytes from log_records where id=?", byte[].class, id));
        assertArrayEquals(signature, db.queryForObject("select signature from log_records where id=?", byte[].class, id));
        Class<org.springframework.dao.DataIntegrityViolationException> violation = org.springframework.dao.DataIntegrityViolationException.class;
        assertThrows(violation, () -> db.update(insert, UUID.randomUUID(), "local", app, stream, 1, bytes, signature, hash, "GENESIS"));
        assertThrows(violation, () -> db.update(insert, id, "local", app, stream, 2, bytes, signature, hash, hash));
        assertThrows(violation, () -> db.update(insert, UUID.randomUUID(), "other", app, stream, 2, bytes, signature, hash, hash));
        assertThrows(violation, () -> db.update(insert, UUID.randomUUID(), "local", legacyApp, stream, 2, bytes, signature, hash, hash));
        assertThrows(violation, () -> db.update(insert, UUID.randomUUID(), "local", app, stream, 2, bytes, signature, hash, "GENESIS"));
        assertThrows(violation, () -> db.update(insert, UUID.randomUUID(), "local", app, stream, 2, bytes, new byte[1], hash, hash));
    }

    @Test
    void registersAndReadsTheRetainedKeyAndPreservesGenesisOnRetry() throws Exception {
        var f = fixture();
        var key = key();
        var result = send(f.admin(), "local", post(f.keys()), key, 201);
        assertEquals(1, result.get("fromSequence").asLong());
        assertEquals(1, result.get("manifestVersion").asLong());
        assertEquals(Sha256Hasher.hash(store.objects.get(f.scope())), result.get("manifestDigest").asText());
        assertEquals(result, send(f.admin(), "local", post(f.keys()), key, 200));
        assertEquals(result, send(f.admin(), "local", get(f.keys()).param("streamId","payments"), null, 200).get(0));
        assertEquals("GENESIS", send(f.admin(), "local", get(f.streams()), null, 200).get(0).get("headHash").asText());
        send(f.admin(), "local", post(f.keys()), key(), 409);
        send(f.admin(), "local", post(f.streams()), Map.of("streamId","payments"), 409);
        send(f.admin(), "local", post(BASE), Map.of("applicationId", f.app()), 409);
    }

    @Test
    void interruptedPublicationCanOnlyResumeWithTheOriginalGrant() throws Exception {
        var f = fixture();
        var key = key();
        store.interruptWrite.set(true);
        send(f.admin(), "local", post(f.keys()), key, 503);
        send(f.admin(), "local", get(f.keys()).param("streamId","payments"), null, 503);
        assertEquals(0, db.queryForObject("select count(*) from producer_keys where public_key=?", Integer.class, key.get("publicKey")));
        byte[] retained = store.objects.get(f.scope()).clone();
        send(f.admin(), "local", post(f.keys()), key(), 409);
        send(f.admin(), "local", post(f.keys()), key, 201);
        assertArrayEquals(retained, store.objects.get(f.scope()));
    }

    @Test
    void missingOrInconsistentEvidenceNeverReplacesTheFirstKey() throws Exception {
        var f = fixture();
        var key = key();
        send(f.admin(), "local", post(f.keys()), key, 201);
        byte[] retained = store.objects.remove(f.scope());
        send(f.admin(), "local", post(f.keys()), key, 503);
        assertFalse(store.objects.containsKey(f.scope()));
        store.objects.put(f.scope(), "{}".getBytes());
        send(f.admin(), "local", get(f.keys()).param("streamId","payments"), null, 503);
        store.objects.put(f.scope(), retained);
        db.update("update producer_keys set public_key=? where public_key=?", key().get("publicKey"), key.get("publicKey"));
        send(f.admin(), "local", get(f.keys()).param("streamId","payments"), null, 503);
    }

    @Test
    void competingFirstKeysCannotBothActivate() throws Exception {
        var f = fixture();
        UUID app = db.queryForObject("select id from applications where application_id=?", UUID.class, f.app());
        var start = new java.util.concurrent.CountDownLatch(1);
        var candidates = List.of(key(), key());
        try (var pool = java.util.concurrent.Executors.newVirtualThreadPerTaskExecutor()) {
            var futures = candidates.stream().map(candidate -> pool.submit(() -> {
                start.await();
                try {
                    return registrations.firstKey("admin", "local", app, "payments", "producer-1", candidate.get("publicKey")).created()
                            ? 201 : 200;
                } catch (ResponseStatusException e) { return e.getStatusCode().value(); }
            })).toList();
            start.countDown();
            var statuses = new ArrayList<Integer>();
            for (var future : futures) statuses.add(future.get(10, java.util.concurrent.TimeUnit.SECONDS));
            assertEquals(Set.of(201,409), new HashSet<>(statuses));
        }
        assertEquals(1, send(f.admin(), "local", get(f.keys()).param("streamId","payments"), null, 200).size());
    }

    @Test
    void missingOrSubstitutedPinnedRootBlocksBootstrapOnAnExistingInstallation() throws Exception {
        Path identity = temp.resolve("fresh-identity");
        Path pin = temp.resolve("fresh-pin");
        RegistryIdentity.initialize(identity, pin);
        var bootstrap = new LocalAdminBootstrap(db, passwords, identity, pin, PASSWORD);
        Files.writeString(pin, key().get("publicKey"));
        assertThrows(java.io.IOException.class, () -> bootstrap.run(null));
        Files.delete(pin);
        assertThrows(java.io.IOException.class, () -> bootstrap.run(null));
        assertFalse(Files.exists(pin));
    }

    @Test
    void enforcesSessionCsrfRoleAndOrganizationAtTheHttpBoundary() throws Exception {
        var f = fixture();
        mvc.perform(get(BASE).header("X-Organization-Id","local")).andExpect(status().isUnauthorized());
        mvc.perform(post(BASE).session(f.admin().session()).header("X-Organization-Id","local")
                .contentType("application/json").content("{\"applicationId\":\"no-csrf\"}")).andExpect(status().isForbidden());
        send(login("reader"), "local", post(BASE), Map.of("applicationId","denied"), 403);
        send(f.admin(), "unknown", post(BASE), Map.of("applicationId","denied"), 403);
        send(f.admin(), "other", post(f.streams()), Map.of("streamId","denied"), 404);
        send(f.admin(), "other", post(f.keys()), key(), 404);
        assertTrue(send(f.admin(), "other", get(BASE), null, 200).isEmpty());
        send(f.admin(), "local", post(f.keys()), Map.of("streamId","payments","keyId","k","publicKey","invalid"), 400);
        assertFalse(store.objects.containsKey(f.scope()));
    }
}
