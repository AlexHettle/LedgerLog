package io.ledgerlog.crypto;

import java.security.*;
import java.security.interfaces.EdECKey;
import java.security.spec.X509EncodedKeySpec;
import java.util.Arrays;
import java.util.Base64;

public final class Ed25519 {
    private Ed25519() {}

    public static String sign(byte[] message, PrivateKey key) {
        try {
            requireEd25519(key);
            Signature engine = Signature.getInstance("Ed25519");
            engine.initSign(key);
            engine.update(message);
            return Base64.getEncoder().encodeToString(engine.sign());
        } catch (GeneralSecurityException e) {
            throw new IllegalArgumentException("Cannot sign with this key", e);
        }
    }

    public static boolean verify(byte[] message, String signature, PublicKey key) {
        byte[] raw;
        try {
            raw = decodeBase64(signature);
        } catch (IllegalArgumentException e) {
            return false;
        }
        if (raw.length != 64) return false;
        try {
            requireEd25519(key);
            Signature engine = Signature.getInstance("Ed25519");
            engine.initVerify(key);
            engine.update(message);
            return engine.verify(raw);
        } catch (GeneralSecurityException | IllegalArgumentException e) {
            return false;
        }
    }

    public static PublicKey decodePublicKey(String spki) {
        byte[] der = decodeBase64(spki);
        try {
            PublicKey key = KeyFactory.getInstance("Ed25519").generatePublic(new X509EncodedKeySpec(der));
            requireEd25519(key);
            if (!Arrays.equals(der, key.getEncoded())) {
                throw new IllegalArgumentException("Noncanonical public key DER");
            }
            return key;
        } catch (GeneralSecurityException e) {
            throw new IllegalArgumentException("Invalid Ed25519 SubjectPublicKeyInfo", e);
        }
    }

    private static void requireEd25519(Key key) {
        if (!(key instanceof EdECKey ed) || !"Ed25519".equals(ed.getParams().getName())) {
            throw new IllegalArgumentException("Expected Ed25519 key");
        }
    }

    private static byte[] decodeBase64(String encoded) {
        if (encoded == null) throw new IllegalArgumentException("Missing Base64 value");
        byte[] bytes = Base64.getDecoder().decode(encoded);
        if (!Base64.getEncoder().encodeToString(bytes).equals(encoded)) {
            throw new IllegalArgumentException("Expected standard padded Base64");
        }
        return bytes;
    }
}
