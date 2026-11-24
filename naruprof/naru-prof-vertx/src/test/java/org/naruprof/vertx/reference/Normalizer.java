package org.naruprof.vertx.reference;

import io.vertx.core.json.DecodeException;
import io.vertx.core.json.Json;
import io.vertx.core.json.JsonArray;
import io.vertx.core.json.JsonObject;
import java.util.Map;
import java.util.TreeMap;
import java.util.regex.Pattern;

/**
 * Masks values that are random or time-dependent by design, so two runs (or two peers) can be
 * compared byte for byte. Only identity/time noise is masked; structure, keys, statuses and all
 * other values must match exactly.
 */
final class Normalizer {
    private static final Pattern CHAT_ID = Pattern.compile("chat_[a-z0-9]+_[a-f0-9]+");
    private static final Pattern MESSAGE_ID = Pattern.compile("msg_[a-z0-9]+_[a-f0-9]+");
    private static final Pattern UUID = Pattern.compile(
            "[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}");
    private static final Pattern ISO_TIME = Pattern.compile(
            "\\d{4}-\\d{2}-\\d{2}T\\d{2}:\\d{2}:\\d{2}(\\.\\d+)?Z");
    /** Each reference peer runs in its own temp home (see {@link ReferencePeer}). */
    private static final Pattern PEER_HOME = Pattern.compile("[^\"\\s]*naruprof-reference-\\d+");
    private static final Pattern LOOPBACK_PORT = Pattern.compile("127\\.0\\.0\\.1:\\d+");
    private static final Pattern TIME_KEY = Pattern.compile("(?i).*(At|Time|time|timestamp|Ms|ms|ts|etag|Etag)$");
    private static final Pattern HEX_KEY = Pattern.compile("(?i).*(id|binding)$");

    private Normalizer() {
    }

    static String normalize(String body) {
        if (body == null || body.isEmpty()) {
            return body;
        }
        try {
            Object parsed = Json.decodeValue(body);
            return Json.encodePrettily(walk(null, parsed));
        } catch (DecodeException notJson) {
            return text(body);
        }
    }

    private static Object walk(String key, Object value) {
        if (value instanceof JsonObject object) {
            Map<String, Object> sorted = new TreeMap<>();
            object.forEach(entry -> sorted.put(entry.getKey(), walk(entry.getKey(), entry.getValue())));
            return new JsonObject(sorted);
        }
        if (value instanceof JsonArray array) {
            JsonArray copy = new JsonArray();
            array.forEach(item -> copy.add(walk(key, item)));
            return copy;
        }
        if (key != null && TIME_KEY.matcher(key).matches() && (value instanceof Number || value instanceof String)) {
            return "<time>";
        }
        if (value instanceof String text) {
            if (key != null && HEX_KEY.matcher(key).matches() && text.matches("[0-9a-f]{16,}")) {
                return "<hex>";
            }
            if (text.matches("[0-9a-f]{64}")) {
                return "<sha256>"; // build-specific content revisions (e.g. core plugin packages)
            }
            return text(text);
        }
        return value;
    }

    private static String text(String value) {
        String result = CHAT_ID.matcher(value).replaceAll("<chat-id>");
        result = MESSAGE_ID.matcher(result).replaceAll("<message-id>");
        result = UUID.matcher(result).replaceAll("<uuid>");
        result = ISO_TIME.matcher(result).replaceAll("<time>");
        result = PEER_HOME.matcher(result).replaceAll("<peer-home>");
        return LOOPBACK_PORT.matcher(result).replaceAll("127.0.0.1:<port>");
    }

    /** Media type without parameters, e.g. {@code application/json}. */
    static String mediaType(String contentType) {
        return contentType == null ? null : contentType.split(";")[0].trim().toLowerCase(java.util.Locale.ROOT);
    }
}
