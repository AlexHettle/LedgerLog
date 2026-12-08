package io.ledgerlog.registration;

import java.io.IOException;
import java.security.Principal;
import java.util.*;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.http.*;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.server.ResponseStatusException;
import software.amazon.awssdk.core.exception.SdkException;

@RestController
@RequestMapping("/api/v1")
@ConditionalOnProperty(name="archives.enabled",havingValue="true")
class ArchiveController {
    private final ArchiveService archives;
    private final ConsoleData data;
    ArchiveController(ArchiveService archives,ConsoleData data) { this.archives=archives; this.data=data; }

    private void operator(Principal actor,String org) {
        if (!Set.of("ADMIN","OPERATOR").contains(data.role(actor,org))) throw new ResponseStatusException(HttpStatus.FORBIDDEN);
    }
    @GetMapping("/archives")
    List<Map<String,Object>> list(Principal actor,@RequestHeader("X-Organization-Id") String org) {
        data.role(actor,org); return archives.list(org);
    }
    @GetMapping("/archives/{id}")
    Map<String,Object> get(Principal actor,@RequestHeader("X-Organization-Id") String org,@PathVariable UUID id) {
        data.role(actor,org); return archives.get(org,id);
    }
    @PostMapping("/archives")
    Map<String,Object> create(Principal actor,@RequestHeader("X-Organization-Id") String org,@RequestBody ArchiveService.Request request) throws IOException {
        operator(actor,org); return archives.create(org,request);
    }
    @PostMapping("/archives/{id}/verify")
    Map<String,Object> verify(Principal actor,@RequestHeader("X-Organization-Id") String org,@PathVariable UUID id) throws IOException {
        operator(actor,org);
        var result=archives.checked(org,id);
        return Map.of("outcome","VERIFIED","firstSequence",result.verified().range().first(),"lastSequence",result.verified().range().last(),
                "eligibleForRemoval",result.eligible());
    }
    record Export(UUID archiveId) {}
    @PostMapping(value="/exports",produces="application/zip")
    ResponseEntity<byte[]> export(Principal actor,@RequestHeader("X-Organization-Id") String org,@RequestBody Export request) throws IOException {
        data.role(actor,org);
        if(request.archiveId()==null) throw new ResponseStatusException(HttpStatus.BAD_REQUEST,"Archive ID required");
        var result=archives.checked(org,request.archiveId());
        return ResponseEntity.ok().header(HttpHeaders.CONTENT_DISPOSITION,"attachment; filename=\""+request.archiveId()+".zip\"")
                .body(result.bytes());
    }

    @ExceptionHandler({IOException.class,IllegalArgumentException.class})
    ResponseEntity<Map<String,String>> mismatch(Exception error) {
        return ResponseEntity.unprocessableEntity().body(Map.of("code","ARCHIVE_MISMATCH","message","Archive or boundary evidence could not be verified"));
    }
    @ExceptionHandler(SdkException.class)
    ResponseEntity<Map<String,String>> storage(SdkException error) {
        if (error instanceof software.amazon.awssdk.services.s3.model.S3Exception s3 && s3.statusCode()==404)
            return ResponseEntity.unprocessableEntity().body(Map.of("code","ARCHIVE_MISMATCH","message","Retained object version is missing"));
        return ResponseEntity.status(503).body(Map.of("code","ARCHIVE_UNAVAILABLE","message","Cannot access retained storage"));
    }
}
