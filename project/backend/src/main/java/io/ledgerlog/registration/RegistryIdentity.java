package io.ledgerlog.registration;

import io.ledgerlog.crypto.Ed25519;
import java.io.IOException;
import java.nio.file.*;
import java.security.*;
import java.security.spec.PKCS8EncodedKeySpec;
import java.util.Base64;
import java.util.List;

final class RegistryIdentity {
    static final String KEY_ID = "local-registry-1";

    private RegistryIdentity() {}

    // The migration process serializes initialization on the foundation row;
    // the private volume is writable only by that process and read-only in the API.
    static void initialize(Path file) throws IOException, GeneralSecurityException {
        if (Files.exists(file)) { load(file); return; }
        KeyPair pair = KeyPairGenerator.getInstance("Ed25519").generateKeyPair();
        Path temporary = Files.createTempFile(file.getParent(), "registry-", ".tmp");
        try {
            var base64 = Base64.getEncoder();
            Files.write(temporary, List.of(base64.encodeToString(pair.getPrivate().getEncoded()),
                    base64.encodeToString(pair.getPublic().getEncoded())));
            Files.move(temporary, file, StandardCopyOption.ATOMIC_MOVE);
        } finally {
            Files.deleteIfExists(temporary);
        }
    }

    static KeyPair load(Path file) throws IOException, GeneralSecurityException {
        var lines = Files.readAllLines(file);
        if (lines.size() != 2) throw new IOException("Incomplete registry identity");
        PrivateKey secret = KeyFactory.getInstance("Ed25519").generatePrivate(
                new PKCS8EncodedKeySpec(Base64.getDecoder().decode(lines.getFirst())));
        PublicKey root = Ed25519.decodePublicKey(lines.getLast());
        byte[] probe = new byte[32];
        new SecureRandom().nextBytes(probe);
        if (!Ed25519.verify(probe, Ed25519.sign(probe, secret), root)) throw new IOException("Registry key mismatch");
        return new KeyPair(root, secret);
    }

    static KeyPair pinned(Path identity, Path pin) throws IOException, GeneralSecurityException {
        KeyPair pair = load(identity);
        PublicKey expected = Ed25519.decodePublicKey(Files.readString(pin).strip());
        if (!expected.equals(pair.getPublic())) throw new IOException("Unexpected registry signer");
        return pair;
    }

    static void initialize(Path identity, Path pin) throws IOException, GeneralSecurityException {
        initialize(identity);
        if (!Files.exists(pin)) {
            var encoded = Base64.getEncoder().encodeToString(load(identity).getPublic().getEncoded());
            Path tmp = Files.createTempFile(pin.getParent(), "root-", ".tmp");
            try {
                Files.writeString(tmp, encoded);
                Files.move(tmp, pin, StandardCopyOption.ATOMIC_MOVE);
            } finally {
                Files.deleteIfExists(tmp);
            }
        }
        pinned(identity, pin);
    }
}
