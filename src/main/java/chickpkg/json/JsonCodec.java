package chickpkg.json;

import com.google.gson.FormattingStyle;
import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonNull;
import com.google.gson.JsonObject;
import com.google.gson.JsonPrimitive;
import com.google.gson.Strictness;
import com.google.gson.ToNumberPolicy;
import com.google.gson.stream.JsonReader;
import com.google.gson.stream.JsonToken;
import com.google.gson.stream.JsonWriter;

import java.io.IOException;
import java.io.StringReader;
import java.io.StringWriter;
import java.util.ArrayList;
import java.util.Collection;
import java.util.IdentityHashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.regex.Pattern;

/**
 * Strict RFC 8259 JSON codec backed by Gson ({@link Strictness#STRICT}).
 * Encapsulates all Gson types inside {@code chickpkg.json}.
 */
public final class JsonCodec {
    private static final int MAX_DEPTH = 64;
    private static final Pattern EXACT_INT_PATTERN = Pattern.compile("-?(?:0|[1-9][0-9]*)");
    private static final FormattingStyle PRETTY_STYLE =
            FormattingStyle.PRETTY.withIndent("  ").withNewline("\n");

    public record VersionedObject(Map<String, Object> object, Long exactIntValue, boolean fieldPresent) {}

    private JsonCodec() {}

    public static Object parse(String text) {
        return toJavaValue(parseElementStrict(text));
    }

    @SuppressWarnings("unchecked")
    public static Map<String, Object> parseObject(String text) {
        Object v = parse(text);
        if (!(v instanceof Map<?, ?>)) {
            throw new IllegalArgumentException("Expected JSON object");
        }
        return (Map<String, Object>) v;
    }

    /**
     * Parses a JSON object in {@link Strictness#STRICT} mode and validates {@code intField}
     * directly on the Gson {@link JsonElement} tree so strings, floats, booleans, nulls,
     * and overflows fail closed before domain deserialization.
     */
    public static VersionedObject parseObjectWithExactIntField(String text, String intField) throws IOException {
        try {
            JsonElement root = parseElementStrict(text);
            if (!root.isJsonObject()) {
                throw new IOException("Expected JSON object");
            }
            JsonObject obj = root.getAsJsonObject();
            boolean present = obj.has(intField);
            Long exactVal = present ? exactInt(obj.get(intField), intField) : null;
            return new VersionedObject(toJavaObject(obj), exactVal, present);
        } catch (IllegalArgumentException e) {
            throw new IOException(e.getMessage(), e);
        }
    }

    private static long exactInt(JsonElement field, String name) throws IOException {
        if (!field.isJsonPrimitive() || !field.getAsJsonPrimitive().isNumber()) {
            throw new IOException("Invalid " + name + ": " + field);
        }
        String raw = field.getAsString();
        if (!EXACT_INT_PATTERN.matcher(raw).matches()) {
            throw new IOException("Invalid " + name + ": " + raw);
        }
        try {
            return Long.parseLong(raw);
        } catch (NumberFormatException e) {
            throw new IOException("Invalid " + name + ": " + raw, e);
        }
    }

    public static String stringify(Object value) {
        return writeJson(value, FormattingStyle.COMPACT, false);
    }

    public static String stringifyPretty(Object value) {
        return writeJson(value, PRETTY_STYLE, true);
    }

    public static String asString(Map<String, Object> obj, String key) {
        Object v = obj == null ? null : obj.get(key);
        return v instanceof String s ? s : null;
    }

    public static Long asLong(Map<String, Object> obj, String key) {
        Object v = obj == null ? null : obj.get(key);
        return v instanceof Long || v instanceof Integer || v instanceof Short || v instanceof Byte
                ? ((Number) v).longValue() : null;
    }

    public static Boolean asBoolean(Map<String, Object> obj, String key) {
        Object v = obj == null ? null : obj.get(key);
        return v instanceof Boolean b ? b : null;
    }

    @SuppressWarnings("unchecked")
    public static Map<String, Object> asObject(Map<String, Object> obj, String key) {
        Object v = obj == null ? null : obj.get(key);
        return v instanceof Map<?, ?> ? (Map<String, Object>) v : null;
    }

    @SuppressWarnings("unchecked")
    public static List<Object> asList(Map<String, Object> obj, String key) {
        Object v = obj == null ? null : obj.get(key);
        return v instanceof List<?> ? (List<Object>) v : null;
    }

    private static JsonElement parseElementStrict(String text) {
        if (text == null) {
            throw new IllegalArgumentException("JSON input is null");
        }
        try (JsonReader reader = new JsonReader(new StringReader(text))) {
            reader.setStrictness(Strictness.STRICT);
            reader.setNestingLimit(MAX_DEPTH);
            if (reader.peek() == JsonToken.END_DOCUMENT) {
                throw new IllegalArgumentException("Unexpected end of JSON");
            }
            JsonElement element = readElement(reader);
            if (reader.peek() != JsonToken.END_DOCUMENT) {
                throw new IllegalArgumentException("Trailing content in JSON");
            }
            return element;
        } catch (IOException e) {
            throw new IllegalArgumentException("Invalid JSON: " + e.getMessage(), e);
        }
    }

    private static String checkedString(String value) {
        if (value.codePoints().anyMatch(c -> c >= 0xd800 && c <= 0xdfff))
            throw new IllegalArgumentException("Lone surrogate in JSON string");
        return value;
    }

    private static JsonElement readElement(JsonReader reader) throws IOException {
        return switch (reader.peek()) {
            case BEGIN_OBJECT -> {
                reader.beginObject();
                JsonObject obj = new JsonObject();
                while (reader.hasNext()) {
                    String name = checkedString(reader.nextName());
                    if (obj.has(name)) throw new IllegalArgumentException("Duplicate JSON key: " + name);
                    obj.add(name, readElement(reader));
                }
                reader.endObject();
                yield obj;
            }
            case BEGIN_ARRAY -> {
                reader.beginArray();
                JsonArray array = new JsonArray();
                while (reader.hasNext()) array.add(readElement(reader));
                reader.endArray();
                yield array;
            }
            case STRING -> new JsonPrimitive(checkedString(reader.nextString()));
            // Keep the numeric spelling so 3e0 and 3.0 cannot become integer schema versions.
            case NUMBER -> new JsonPrimitive(ToNumberPolicy.LAZILY_PARSED_NUMBER.readNumber(reader));
            case BOOLEAN -> new JsonPrimitive(reader.nextBoolean());
            case NULL -> {
                reader.nextNull();
                yield JsonNull.INSTANCE;
            }
            default -> throw new IllegalArgumentException("Expected JSON value at " + reader.getPath());
        };
    }

    private static Object toJavaValue(JsonElement el) {
        if (el == null || el.isJsonNull()) {
            return null;
        }
        if (el.isJsonObject()) {
            return toJavaObject(el.getAsJsonObject());
        }
        if (el.isJsonArray()) {
            JsonArray arr = el.getAsJsonArray();
            List<Object> list = new ArrayList<>(arr.size());
            for (JsonElement item : arr) {
                list.add(toJavaValue(item));
            }
            return list;
        }
        if (el.isJsonPrimitive()) {
            JsonPrimitive p = el.getAsJsonPrimitive();
            if (p.isBoolean()) return p.getAsBoolean();
            if (p.isString()) return p.getAsString();
            if (p.isNumber()) {
                String raw = p.getAsString();
                if (EXACT_INT_PATTERN.matcher(raw).matches()) {
                    try {
                        return Long.parseLong(raw);
                    } catch (NumberFormatException ignored) {
                        return parseFiniteDouble(raw);
                    }
                }
                return parseFiniteDouble(raw);
            }
        }
        throw new IllegalArgumentException("Unsupported JSON element: " + el);
    }

    private static Map<String, Object> toJavaObject(JsonObject obj) {
        Map<String, Object> map = new LinkedHashMap<>(obj.size());
        for (var entry : obj.entrySet()) {
            map.put(entry.getKey(), toJavaValue(entry.getValue()));
        }
        return map;
    }

    private static Double parseFiniteDouble(String raw) {
        double d = Double.parseDouble(raw);
        if (!Double.isFinite(d)) {
            throw new IllegalArgumentException("Non-finite number: " + raw);
        }
        return d;
    }

    private static String writeJson(Object value, FormattingStyle style, boolean trailingNewline) {
        StringWriter sw = new StringWriter(trailingNewline ? 256 : 128);
        try (JsonWriter writer = new JsonWriter(sw)) {
            writer.setStrictness(Strictness.STRICT);
            writer.setFormattingStyle(style);
            writer.setHtmlSafe(false);
            writer.setSerializeNulls(true);
            writeValue(writer, value, new IdentityHashMap<>());
            writer.flush();
        } catch (IOException e) {
            throw new IllegalArgumentException("Failed to serialize JSON: " + e.getMessage(), e);
        }
        if (trailingNewline) {
            sw.write('\n');
        }
        return sw.toString();
    }

    private static void writeValue(JsonWriter writer, Object value,
            IdentityHashMap<Object, Boolean> ancestors) throws IOException {
        if (value == null) {
            writer.nullValue();
        } else if (value instanceof Boolean b) {
            writer.value(b.booleanValue());
        } else if (value instanceof Number n) {
            if (n instanceof Long || n instanceof Integer || n instanceof Short || n instanceof Byte) {
                writer.value(n.longValue());
            } else if (n instanceof Double d) {
                if (!Double.isFinite(d)) throw new IllegalArgumentException("Non-finite number");
                writer.value(d.doubleValue());
            } else if (n instanceof Float f) {
                if (!Float.isFinite(f)) throw new IllegalArgumentException("Non-finite number");
                writer.value(f.floatValue());
            } else {
                writer.value(n);
            }
        } else if (value instanceof String s) {
            writer.value(s);
        } else if (value instanceof Map<?, ?> || value instanceof Collection<?>) {
            if (ancestors.size() >= MAX_DEPTH) throw new IllegalArgumentException("JSON nesting limit exceeded");
            if (ancestors.put(value, true) != null) throw new IllegalArgumentException("Cyclic JSON value");
            if (value instanceof Map<?, ?> map) {
                writer.beginObject();
                for (var e : map.entrySet()) {
                    if (!(e.getKey() instanceof String key)) {
                        throw new IllegalArgumentException("JSON object keys must be non-null strings");
                    }
                    writer.name(key);
                    writeValue(writer, e.getValue(), ancestors);
                }
                writer.endObject();
            } else {
                writer.beginArray();
                for (Object item : (Collection<?>) value) writeValue(writer, item, ancestors);
                writer.endArray();
            }
            ancestors.remove(value);
        } else {
            throw new IllegalArgumentException("Unsupported JSON value type: " + value.getClass().getName());
        }
    }
}
