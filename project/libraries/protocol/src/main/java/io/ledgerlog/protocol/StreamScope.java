package io.ledgerlog.protocol;

public record StreamScope(String organizationId, String applicationId, String streamId) {
    public StreamScope {
        WireFields.identifier(organizationId);
        WireFields.identifier(applicationId);
        WireFields.identifier(streamId);
    }
}
