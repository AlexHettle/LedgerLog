package io.ledgerlog.registration;

import com.fasterxml.jackson.core.*;
import jakarta.servlet.http.HttpServletRequest;
import java.io.IOException;
import java.util.*;
import java.util.concurrent.Semaphore;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Profile;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.dao.TransientDataAccessException;
import org.springframework.http.*;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.server.ResponseStatusException;
import static org.springframework.http.HttpStatus.*;

@RestController
@RequestMapping("/api/v1/logs")
@Profile("api")
class IngestionController {
    private static final JsonFactory JSON = JsonFactory.builder().streamReadConstraints(
            StreamReadConstraints.builder().maxNestingDepth(132).build()).build();
    private final ProducerCredentials credentials;
    private final IngestionService ingestion;
    private final VerificationJobs jobs;
    private final ProducerRateLimit rate;
    private final int recordBytes, batchBytes, batchCount;
    private final Semaphore slots;

    IngestionController(ProducerCredentials credentials, IngestionService ingestion, ProducerRateLimit rate, VerificationJobs jobs,
                        @Value("${ingestion.record-bytes:65536}") int recordBytes,
                        @Value("${ingestion.batch-bytes:8388608}") int batchBytes,
                        @Value("${ingestion.batch-count:500}") int batchCount,
                        @Value("${ingestion.concurrent-requests:16}") int concurrency) {
        if (recordBytes < 1 || recordBytes > 65536 || batchBytes < recordBytes || batchBytes >= Integer.MAX_VALUE
                || batchCount < 1 || concurrency < 1) throw new IllegalArgumentException("Invalid ingestion limits");
        this.credentials = credentials;
        this.ingestion = ingestion;
        this.jobs = jobs;
        this.rate = rate;
        this.recordBytes = recordBytes;
        this.batchBytes = batchBytes;
        this.batchCount = batchCount;
        this.slots = new Semaphore(concurrency);
    }

    @PostMapping(consumes = MediaType.APPLICATION_JSON_VALUE)
    ResponseEntity<?> single(HttpServletRequest request) throws IOException { return receive(request, false); }

    @PostMapping(path="/batch", consumes = MediaType.APPLICATION_JSON_VALUE)
    ResponseEntity<?> batch(HttpServletRequest request) throws IOException { return receive(request, true); }

    private ResponseEntity<?> receive(HttpServletRequest request, boolean batch) throws IOException {
        if (!slots.tryAcquire()) return retry();
        try {
            String bearer = request.getHeader("Authorization");
            if (!rate.allow(credentials.checkToken(bearer, false)))
                return ResponseEntity.status(TOO_MANY_REQUESTS).header("Retry-After","1")
                        .body(new RegistrationErrors.Problem("TOO_MANY_REQUESTS","Producer request rate exceeded",UUID.randomUUID()));
            int limit = batch ? batchBytes : recordBytes;
            if (request.getContentLengthLong() > limit) throw tooLarge();
            byte[] body = request.getInputStream().readNBytes(limit+1);
            if (body.length > limit) throw tooLarge();
            var entries = parse(body, batch);
            var result = ingestion.commit(bearer, entries);
            return ResponseEntity.status(result.accepted() == 0 ? OK : CREATED)
                    .body(batch ? result : result.records().getFirst());
        } catch (IngestionService.Conflict conflict) {
            if (conflict.competing!=null) jobs.rejected(conflict.boundary.scope(),conflict.competing);
            throw conflict;
        } finally {
            slots.release();
        }
    }

    private List<IngestionService.Entry> parse(byte[] body, boolean batch) {
        try (var parser = JSON.createParser(body)) {
            expect(parser, JsonToken.START_OBJECT);
            if (!batch) {
                parser.skipChildren();
                expect(parser, null);
                return List.of(IngestionService.Entry.parse(body));
            }
            expect(parser, JsonToken.FIELD_NAME);
            if (!"records".equals(parser.currentName())) throw malformed();
            expect(parser, JsonToken.START_ARRAY);
            record Slice(int start, int end) {}
            var slices = new ArrayList<Slice>();
            while (parser.nextToken() == JsonToken.START_OBJECT) {
                if (slices.size() == batchCount) throw tooLarge();
                int start = Math.toIntExact(parser.currentTokenLocation().getByteOffset());
                parser.skipChildren();
                int end = Math.toIntExact(parser.currentLocation().getByteOffset());
                if (start < 0 || end < start || end > body.length) throw malformed();
                if (end-start > recordBytes) throw tooLarge();
                slices.add(new Slice(start,end));
            }
            if (slices.isEmpty() || parser.currentToken() != JsonToken.END_ARRAY) throw malformed();
            expect(parser, JsonToken.END_OBJECT);
            expect(parser, null);
            return slices.stream().map(s -> IngestionService.Entry.parse(Arrays.copyOfRange(body,s.start(),s.end()))).toList();
        } catch (IOException e) { throw malformed(); }
    }

    private static void expect(JsonParser parser, JsonToken token) throws IOException {
        if (parser.nextToken() != token) throw malformed();
    }
    private static ResponseStatusException malformed() { return new ResponseStatusException(BAD_REQUEST, "Malformed JSON request"); }
    private static ResponseStatusException tooLarge() { return new ResponseStatusException(PAYLOAD_TOO_LARGE, "Ingestion limit exceeded"); }

    @ExceptionHandler(IngestionService.Conflict.class)
    ResponseEntity<?> conflict(IngestionService.Conflict e) {
        return ResponseEntity.status(CONFLICT).body(Map.of("code","CONFLICT","message",e.getMessage(),"requestId",UUID.randomUUID(),
                "expectedSequence",e.boundary.head()+1,"expectedPreviousHash",e.boundary.headHash()));
    }

    @ExceptionHandler(DuplicateKeyException.class)
    ResponseEntity<?> collision() {
        return ResponseEntity.status(CONFLICT).body(new RegistrationErrors.Problem("CONFLICT","Record ID or sequence already exists",UUID.randomUUID()));
    }

    @ExceptionHandler({TransientDataAccessException.class, org.springframework.dao.DataAccessResourceFailureException.class})
    ResponseEntity<?> retry() {
        return ResponseEntity.status(SERVICE_UNAVAILABLE).header("Retry-After","1")
                .body(new RegistrationErrors.Problem("SERVICE_UNAVAILABLE","Ingestion is busy",UUID.randomUUID()));
    }

    @ExceptionHandler(org.springframework.dao.DataAccessException.class)
    ResponseEntity<?> storageError(org.springframework.dao.DataAccessException error) {
        if (error.getMostSpecificCause() instanceof java.sql.SQLException sql
                && sql.getSQLState() != null && sql.getSQLState().startsWith("22")) {
            return ResponseEntity.unprocessableEntity().body(new RegistrationErrors.Problem(
                    "UNPROCESSABLE_ENTITY","Record fields cannot be represented in storage",UUID.randomUUID()));
        }
        throw error;
    }
}
