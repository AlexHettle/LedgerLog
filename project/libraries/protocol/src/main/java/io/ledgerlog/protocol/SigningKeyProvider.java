package io.ledgerlog.protocol;

import java.security.PrivateKey;

@FunctionalInterface
public interface SigningKeyProvider {
    PrivateKey signingKey(DocumentType purpose, StreamScope scope, String keyId);
}
