package io.ledgerlog.registration;

import java.security.Principal;
import java.util.List;
import java.util.UUID;
import org.springframework.context.annotation.Profile;
import org.springframework.http.*;
import org.springframework.web.bind.annotation.*;

@RestController
@RequestMapping("/api/v1/applications")
@Profile("api")
class RegistrationController {
    private final AdminRegistration registration;
    RegistrationController(AdminRegistration registration) { this.registration = registration; }

    record AppInput(String applicationId) {}
    record ApplicationState(Boolean enabled) {}
    record StreamInput(String streamId) {}
    record KeyInput(String streamId, String keyId, String publicKey, Long expectedVersion, Long expectedHead) {}
    record Boundary(String streamId, Long expectedVersion, Long expectedHead) {}

    @PostMapping
    @ResponseStatus(HttpStatus.CREATED)
    AdminRegistration.Application application(Principal user, @RequestHeader("X-Organization-Id") String org,
                                             @RequestBody AppInput input) {
        return registration.createApplication(user.getName(), org, input.applicationId());
    }

    @GetMapping
    List<AdminRegistration.Application> applications(Principal user, @RequestHeader("X-Organization-Id") String org) {
        return registration.applications(user.getName(), org);
    }

    @GetMapping("/{app}")
    AdminRegistration.Application application(Principal user, @RequestHeader("X-Organization-Id") String org,
                                              @PathVariable UUID app) {
        return registration.application(user.getName(), org, app);
    }

    @PatchMapping("/{app}")
    AdminRegistration.Application setEnabled(Principal user, @RequestHeader("X-Organization-Id") String org,
                                           @PathVariable UUID app, @RequestBody ApplicationState input) {
        return registration.setEnabled(user.getName(), org, app, input.enabled());
    }

    @PostMapping("/{app}/streams")
    @ResponseStatus(HttpStatus.CREATED)
    AdminRegistration.LogStream stream(Principal user, @RequestHeader("X-Organization-Id") String org,
                                       @PathVariable UUID app, @RequestBody StreamInput input) {
        return registration.createStream(user.getName(), org, app, input.streamId());
    }

    @GetMapping("/{app}/streams")
    List<AdminRegistration.LogStream> streams(Principal user, @RequestHeader("X-Organization-Id") String org,
                                              @PathVariable UUID app) {
        return registration.streams(user.getName(), org, app);
    }

    @PostMapping("/{app}/keys")
    ResponseEntity<AdminRegistration.ProducerKey> key(Principal user, @RequestHeader("X-Organization-Id") String org,
                                                      @PathVariable UUID app, @RequestBody KeyInput input) {
        if (input.expectedVersion() != null || input.expectedHead() != null) {
            var revision = registration.rotate(user.getName(), org, app, input.streamId(), input.keyId(), input.publicKey(),
                    required(input.expectedVersion()), required(input.expectedHead()));
            return ResponseEntity.ok(AdminRegistration.view(revision.keys().getLast(), revision));
        }
        var result = registration.firstKey(user.getName(), org, app, input.streamId(), input.keyId(), input.publicKey());
        return ResponseEntity.status(result.created() ? HttpStatus.CREATED : HttpStatus.OK).body(result.key());
    }

    @GetMapping("/{app}/keys")
    List<AdminRegistration.ProducerKey> keys(Principal user, @RequestHeader("X-Organization-Id") String org,
                                            @PathVariable UUID app, @RequestParam String streamId) {
        return registration.keys(user.getName(), org, app, streamId);
    }

    @PostMapping("/{app}/keys/{keyId}/revoke")
    RegistryDocuments.Revision revoke(Principal user, @RequestHeader("X-Organization-Id") String org,
                                      @PathVariable UUID app, @PathVariable String keyId, @RequestBody Boundary input) {
        return registration.revoke(user.getName(), org, app, input.streamId(), keyId,
                required(input.expectedVersion()), required(input.expectedHead()));
    }

    // The wire protocol also allows identifiers that cannot occupy a single URL path segment.
    @PostMapping(value = "/{app}/keys/revoke", params = "keyId")
    RegistryDocuments.Revision revokeByQuery(Principal user, @RequestHeader("X-Organization-Id") String org,
                                             @PathVariable UUID app, @RequestParam String keyId, @RequestBody Boundary input) {
        return revoke(user, org, app, keyId, input);
    }

    @GetMapping("/{app}/key-registry")
    RegistryDocuments.Revision registry(Principal user, @RequestHeader("X-Organization-Id") String org,
                                      @PathVariable UUID app, @RequestParam String streamId, @RequestParam(required=false) Long version) {
        return registration.revision(user.getName(), org, app, streamId, version);
    }

    private static long required(Long value) {
        if (value == null) throw new org.springframework.web.server.ResponseStatusException(HttpStatus.BAD_REQUEST, "Missing registry boundary");
        return value;
    }
}
