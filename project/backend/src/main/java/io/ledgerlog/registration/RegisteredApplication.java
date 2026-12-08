package io.ledgerlog.registration;

import jakarta.persistence.*;
import java.util.UUID;

@Entity
@Table(name = "applications")
class RegisteredApplication {
    @Id private UUID id;
    @Column(name = "organization_id") private String organizationId;
    @Column(name = "application_id") private String applicationId;
    private boolean enabled;

    protected RegisteredApplication() {}

    AdminRegistration.Application view() {
        return new AdminRegistration.Application(id, applicationId, enabled);
    }

}
