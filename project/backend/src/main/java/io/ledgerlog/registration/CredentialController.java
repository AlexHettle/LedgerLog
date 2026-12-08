package io.ledgerlog.registration;

import java.security.Principal;
import java.util.*;
import org.springframework.context.annotation.Profile;
import org.springframework.http.HttpStatus;
import org.springframework.web.bind.annotation.*;

@RestController
@RequestMapping("/api/v1")
@Profile("api")
class CredentialController {
    private final ProducerCredentials credentials;
    CredentialController(ProducerCredentials credentials) { this.credentials = credentials; }

    record ScopeInput(List<String> streamIds) {}
    record Head(String streamId, long sequence, String headHash) {}

    @PostMapping("/applications/{app}/credentials")
    @ResponseStatus(HttpStatus.CREATED)
    ProducerCredentials.Issued issue(Principal user, @RequestHeader("X-Organization-Id") String org,
                                     @PathVariable UUID app, @RequestBody ScopeInput input) {
        return credentials.issue(user.getName(), org, app, input.streamIds());
    }

    @GetMapping("/applications/{app}/credentials")
    List<ProducerCredentials.Metadata> list(Principal user, @RequestHeader("X-Organization-Id") String org,
                                            @PathVariable UUID app) {
        return credentials.list(user.getName(), org, app);
    }

    @PostMapping("/applications/{app}/credentials/{credential}/revoke")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    void revoke(Principal user, @RequestHeader("X-Organization-Id") String org,
                @PathVariable UUID app, @PathVariable UUID credential) {
        credentials.revoke(user.getName(), org, app, credential);
    }

    @GetMapping("/streams/{stream}/head")
    Head head(@PathVariable UUID stream, @RequestHeader(value="Authorization", required=false) String token) {
        var access = credentials.authenticate(token, stream);
        return new Head(access.streamId(), access.sequence(), access.headHash());
    }
}
