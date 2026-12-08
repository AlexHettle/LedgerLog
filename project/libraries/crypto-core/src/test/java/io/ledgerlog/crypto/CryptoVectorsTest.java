package io.ledgerlog.crypto;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import java.nio.charset.StandardCharsets;
import java.security.KeyFactory;
import java.security.KeyPairGenerator;
import java.security.spec.PKCS8EncodedKeySpec;
import java.util.*;
import static org.junit.jupiter.api.Assertions.*;

class CryptoVectorsTest {
    private static byte[] utf8(String s) { return s.getBytes(StandardCharsets.UTF_8); }
    private static byte[] hex(String hex) { return HexFormat.of().parseHex(hex); }
    private static String base64(byte[] bytes) { return Base64.getEncoder().encodeToString(bytes); }

    @Test
    void sha256KnownAnswers() {
        assertEquals("e3b0c44298fc1c149afbf4c8996fb92427ae41e4649b934ca495991b7852b855",
                Sha256Hasher.hash(new byte[0]));
        assertEquals("ba7816bf8f01cfea414140de5dae2223b00361a396177a9cb410ff61f20015ad",
                Sha256Hasher.hash(utf8("abc")));
    }

    @Test
    void rfc8032Section71TestOne() throws Exception {
        // Published RFC test seed and public key, wrapped in PKCS#8 and SPKI respectively.
        var privateKey = KeyFactory.getInstance("Ed25519").generatePrivate(new PKCS8EncodedKeySpec(
                hex("302e020100300506032b6570042204209d61b19deffd5a60ba844af492ec2cc44449c5697b326919703bac031cae7f60")));
        var publicKey = Ed25519.decodePublicKey(base64(hex(
                "302a300506032b6570032100d75a980182b10ab7d54bfed3c964073a0ee172f3daa62325af021a68f707511a")));
        var signature = base64(hex("e5564300c360ac729086e2cc806e828a84877f1eb8e5d974d873e06522490155"
                + "5fb8821590a33bacc61e39701cf9b46bd25bf5f0595bbe24655141438e7a100b"));
        assertEquals(signature, Ed25519.sign(new byte[0], privateKey));
        assertTrue(Ed25519.verify(new byte[0], signature, publicKey));
        for (String malformed : List.of(signature.stripTrailing().replace("=", ""), signature + "\n", "AA==", "*")) {
            assertFalse(Ed25519.verify(new byte[0], malformed, publicKey));
        }
        assertFalse(Ed25519.verify(utf8("changed"), signature, publicKey));
        var wrongCurve = KeyPairGenerator.getInstance("Ed448").generateKeyPair();
        assertFalse(Ed25519.verify(new byte[0], signature, wrongCurve.getPublic()));
        assertThrows(IllegalArgumentException.class, () -> Ed25519.sign(new byte[0], wrongCurve.getPrivate()));
        assertThrows(IllegalArgumentException.class, () -> Ed25519.decodePublicKey(base64(wrongCurve.getPublic().getEncoded())));
        byte[] padded = Arrays.copyOf(publicKey.getEncoded(), publicKey.getEncoded().length + 1);
        assertThrows(IllegalArgumentException.class, () -> Ed25519.decodePublicKey(base64(padded)));
        assertThrows(IllegalArgumentException.class, () -> Ed25519.decodePublicKey("not-a-key"));
    }

    @Test
    void rfc8785SerializationExamples() {
        assertArrayEquals(utf8("[333333333.3333333,1e+30,4.5,0.002,1e-27]"),
                CanonicalJsonSerializer.canonicalize(utf8("[333333333.33333329,1E30,4.50,2e-3,0.000000000000000000000000001]")));
        assertArrayEquals(utf8("{\"\\r\":1,\"1\":2,\"\u0080\":3,\"ö\":4,\"€\":5,\"😀\":6,\"דּ\":7}"),
                CanonicalJsonSerializer.canonicalize(utf8("{\"€\":5,\"\\r\":1,\"דּ\":7,\"1\":2,\"😀\":6,\"\u0080\":3,\"ö\":4}")));
        assertArrayEquals(utf8("{\"a\":[{\"a\":0,\"b\":true}],\"b\":null}"),
                CanonicalJsonSerializer.canonicalize(utf8("{ \"b\":null,\"a\":[{\"b\":true,\"a\":-0.0}]}")));
        assertFalse(Arrays.equals(CanonicalJsonSerializer.canonicalize(utf8("[\"é\"]")),
                CanonicalJsonSerializer.canonicalize(utf8("[\"e\\u0301\"]"))));
    }

    @ParameterizedTest
    @ValueSource(strings = {"", " ", "[]", "{}{}", "{\"x\":null,\"x\":2}", "{\"v\":[{\"x\":1,\"\\u0078\":2}]}",
            "{\"x\":NaN}", "{\"x\":Infinity}", "{\"x\":01}", "{\"x\":1e999}", "{\"x\":1e-999}",
            "{\"x\":9007199254740992}", "{\"x\":-9007199254740992.0}", "{\"x\":0.123456789012345678901}",
            "{\"x\":\"\\uD800\"}", "{\"\\udfff\":null}", "{\"a\":1,}", "{\"x\":[}"})
    void rejectsInvalidWireObjects(String source) {
        assertThrows(IllegalArgumentException.class, () -> CanonicalJsonSerializer.parseProtocolObject(utf8(source)));
    }

    @Test
    void validatesEncodingAndNumericBoundaries() {
        assertThrows(IllegalArgumentException.class, () -> CanonicalJsonSerializer.parseProtocolObject(
                new byte[]{'{','"','a','"',':','"',(byte)0xc0,(byte)0x80,'"','}'}));
        String nested = "{\"v\":" + "[".repeat(130) + "1" + "]".repeat(130) + "}";
        assertThrows(IllegalArgumentException.class, () -> CanonicalJsonSerializer.parseProtocolObject(utf8(nested)));
        String input = "{\"a\":9007199254740991,\"b\":-9007199254740991,\"c\":5e-324,\"large\":\"9007199254740992\"}";
        assertArrayEquals(utf8(input), CanonicalJsonSerializer.encode(CanonicalJsonSerializer.parseProtocolObject(utf8(input))));
    }
}
