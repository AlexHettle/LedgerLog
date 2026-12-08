package io.ledgerlog.crypto;

import com.fasterxml.jackson.core.*;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.erdtman.jcs.JsonCanonicalizer;
import org.erdtman.jcs.NumberToJSON;

import java.io.IOException;
import java.math.BigDecimal;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;

public final class CanonicalJsonSerializer {
    public static final long MAX_SAFE_INTEGER = 9_007_199_254_740_991L;
    private static final JsonFactory FACTORY = JsonFactory.builder()
            .enable(StreamReadFeature.STRICT_DUPLICATE_DETECTION)
            .streamReadConstraints(StreamReadConstraints.builder().maxNestingDepth(128).build())
            .build();
    private static final ObjectMapper JSON = new ObjectMapper(FACTORY);

    private CanonicalJsonSerializer() {}

    /** RFC 8785 canonical UTF-8 for a JSON object or array. */
    public static byte[] canonicalize(byte[] json) {
        return canonicalize(json, false);
    }

    /** Apply LedgerLog's stricter numeric profile before a tree parser can round input. */
    public static ObjectNode parseProtocolObject(byte[] json) {
        try {
            JsonNode tree = JSON.readTree(canonicalize(json, true));
            if (tree instanceof ObjectNode object) return object;
            throw new IllegalArgumentException("Expected a JSON object");
        } catch (IOException e) {
            throw new IllegalArgumentException("Invalid canonical object", e);
        }
    }

    public static byte[] encode(ObjectNode document) {
        try {
            return canonicalize(JSON.writeValueAsBytes(document));
        } catch (IOException e) {
            throw new IllegalArgumentException("Cannot encode document", e);
        }
    }

    private static byte[] canonicalize(byte[] json, boolean exactNumbers) {
        try {
            String source = StandardCharsets.UTF_8.newDecoder().decode(ByteBuffer.wrap(json)).toString();
            try (JsonParser parser = FACTORY.createParser(source)) {
                for (JsonToken token; (token = parser.nextToken()) != null;) {
                    if (token == JsonToken.FIELD_NAME || token == JsonToken.VALUE_STRING) {
                        if (!StandardCharsets.UTF_8.newEncoder().canEncode(parser.getText())) {
                            throw new IllegalArgumentException("Unpaired Unicode surrogate");
                        }
                    } else if (exactNumbers && token.isNumeric()) {
                        validateNumber(parser.getText());
                    }
                }
            }
            return new JsonCanonicalizer(source).getEncodedUTF8();
        } catch (IOException | NumberFormatException | ArithmeticException e) {
            throw new IllegalArgumentException("Invalid JSON or unsupported number", e);
        }
    }

    private static void validateNumber(String token) throws IOException {
        BigDecimal decimal = new BigDecimal(token);
        if (decimal.stripTrailingZeros().scale() <= 0
                && decimal.abs().compareTo(BigDecimal.valueOf(MAX_SAFE_INTEGER)) > 0) {
            throw new IllegalArgumentException("Integer outside safe range");
        }
        String jcs = NumberToJSON.serializeNumber(decimal.doubleValue());
        if (decimal.compareTo(new BigDecimal(jcs)) != 0) {
            throw new IllegalArgumentException("Number loses precision in JCS");
        }
    }
}
