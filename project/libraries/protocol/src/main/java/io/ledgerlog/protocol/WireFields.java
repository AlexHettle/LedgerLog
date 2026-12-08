package io.ledgerlog.protocol;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import io.ledgerlog.crypto.CanonicalJsonSerializer;

import java.nio.charset.StandardCharsets;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.time.format.DateTimeParseException;
import java.time.format.ResolverStyle;
import java.util.Set;
import java.util.regex.Pattern;

final class WireFields {
    static final Pattern HASH = Pattern.compile("[0-9a-f]{64}");
    private static final DateTimeFormatter TIME = DateTimeFormatter
            .ofPattern("uuuu-MM-dd'T'HH:mm:ss.SSS'Z'", java.util.Locale.ROOT)
            .withResolverStyle(ResolverStyle.STRICT);

    private WireFields() {}

    static void exactly(ObjectNode obj, Set<String> fields) {
        require(obj.size() == fields.size() && fields.stream().allMatch(obj::has), "Unexpected or missing fields");
    }

    static String text(ObjectNode obj, String field) {
        JsonNode value = obj.path(field);
        require(value.isTextual(), "Expected string for " + field);
        return value.textValue();
    }

    static String identifier(String value) {
        require(value != null && !value.isEmpty() && StandardCharsets.UTF_8.newEncoder().canEncode(value)
                        && value.getBytes(StandardCharsets.UTF_8).length <= 128,
                "Expected identifier of 1 to 128 UTF-8 bytes");
        return value;
    }

    static long integer(ObjectNode obj, String field, long minimum) {
        JsonNode value = obj.path(field);
        require(value.isIntegralNumber() && value.canConvertToLong(), "Expected integer for " + field);
        long n = value.longValue();
        require(n >= minimum && n <= CanonicalJsonSerializer.MAX_SAFE_INTEGER, "Out of range: " + field);
        return n;
    }

    static void timestamp(String value) {
        require(value.length() == 24, "Expected millisecond UTC timestamp");
        try {
            LocalDateTime.parse(value, TIME);
        } catch (DateTimeParseException e) {
            throw new IllegalArgumentException("Invalid UTC timestamp", e);
        }
    }

    static void previous(long position, String hash) {
        require(position == 1 ? hash.equals("GENESIS") : HASH.matcher(hash).matches(), "Invalid predecessor");
    }

    static void require(boolean condition, String reason) {
        if (!condition) throw new IllegalArgumentException(reason);
    }
}
