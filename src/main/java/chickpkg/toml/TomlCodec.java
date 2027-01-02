package chickpkg.toml;

import org.tomlj.MutableTomlArray;
import org.tomlj.MutableTomlTable;
import org.tomlj.Toml;
import org.tomlj.TomlArray;
import org.tomlj.TomlParseError;
import org.tomlj.TomlParseResult;
import org.tomlj.TomlTable;
import org.tomlj.TomlVersion;
import org.tomlj.TomlWriteOptions;

import java.io.IOException;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.LocalTime;
import java.time.OffsetDateTime;
import java.util.ArrayList;
import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;

/**
 * Full TOML v1.0 codec backed by TomlJ with fail-closed error checking and
 * source-preserving edits (preserving user comments, blank lines, key order, and unknown keys).
 * Encapsulates all TomlJ types inside {@code chickpkg.toml}.
 */
public final class TomlCodec {
    private static final TomlWriteOptions PRESERVE_LAYOUT = TomlWriteOptions.defaults()
            .keep(TomlWriteOptions.Keep.LAYOUT)
            .withLineSeparator("\n");

    private TomlCodec() {}

    public static Map<String, Object> parse(String text) throws IOException {
        return toJavaMap(parseStrict(text));
    }

    public static String stringify(Map<String, Object> root) {
        MutableTomlTable table = MutableTomlTable.create();
        populateFreshTable(table, root);
        return table.toToml(PRESERVE_LAYOUT);
    }

    /**
     * Updates top-level entries in an existing TOML document (or creates a new one when
     * {@code existingToml} is null), preserving existing comments, blank lines, key order,
     * and unknown sections/keys. Fails closed if {@code existingToml} has TOML syntax errors.
     */
    public static String updateTable(
            String existingToml,
            Map<String, Object> updates,
            List<List<String>> removePaths
    ) throws IOException {
        MutableTomlTable doc = existingToml == null ? MutableTomlTable.create() : parseStrict(existingToml);
        if (removePaths != null) {
            for (List<String> path : removePaths) {
                if (path == null || path.isEmpty()) continue;
                List<String> parent = path.subList(0, path.size() - 1);
                if (!parent.isEmpty() && !doc.isTable(parent)) continue;
                if (doc.contains(path)) {
                    doc.remove(path);
                    if (!parent.isEmpty() && doc.isTable(parent)) {
                        TomlTable table = doc.getTable(parent);
                        if (table.isEmpty() && table.elements().isEmpty() && doc.comments(parent).isEmpty()) {
                            doc.remove(parent);
                        }
                    }
                }
            }
        }
        if (updates != null) {
            for (var e : updates.entrySet()) {
                setIfChanged(doc, e.getKey(), e.getValue());
            }
        }
        return serializeChecked(doc, existingToml);
    }

    /**
     * Updates {@code [kubo]}, {@code [policy]}, and {@code [[subscriptions]]} inside an existing
     * {@code config.toml} document while preserving user comments, blank lines, key order,
     * and unknown keys/tables. Fails closed if {@code existingToml} has TOML syntax errors.
     */
    public static String updateConfigDocument(
            String existingToml,
            Map<String, Object> kuboUpdates,
            Map<String, Object> policyUpdates,
            List<Map<String, Object>> subscriptions
    ) throws IOException {
        return updateConfigDocument(existingToml, kuboUpdates, policyUpdates, subscriptions, null);
    }

    /** As above; {@code uiUpdates} (nullable = leave {@code [ui]} untouched) edits keys inside {@code [ui]}. */
    public static String updateConfigDocument(
            String existingToml,
            Map<String, Object> kuboUpdates,
            Map<String, Object> policyUpdates,
            List<Map<String, Object>> subscriptions,
            Map<String, Object> uiUpdates
    ) throws IOException {
        MutableTomlTable doc = existingToml == null ? MutableTomlTable.create() : parseStrict(existingToml);
        MutableTomlTable kubo = getOrReplaceTable(doc, "kubo");
        for (var e : kuboUpdates.entrySet()) {
            setIfChanged(kubo, e.getKey(), e.getValue());
        }
        MutableTomlTable policy = getOrReplaceTable(doc, "policy");
        for (var e : policyUpdates.entrySet()) {
            setIfChanged(policy, e.getKey(), e.getValue());
        }
        reconcileTableArrayById(doc, "subscriptions", subscriptions);
        if (uiUpdates != null) {
            MutableTomlTable ui = getOrReplaceTable(doc, "ui");
            for (var e : uiUpdates.entrySet()) {
                setIfChanged(ui, e.getKey(), e.getValue());
            }
        }
        return serializeChecked(doc, existingToml);
    }

    private static String serializeChecked(MutableTomlTable doc, String existingToml) throws IOException {
        String separator = existingToml != null && existingToml.contains("\r\n") ? "\r\n" : "\n";
        String out = doc.toToml(PRESERVE_LAYOUT.withLineSeparator(separator));
        parseStrict(out);
        return out;
    }

    public static String asString(Map<String, Object> m, String k) {
        Object v = m == null ? null : m.get(k);
        return v instanceof String s ? s : null;
    }

    public static Long asLong(Map<String, Object> m, String k) {
        Object v = m == null ? null : m.get(k);
        return v instanceof Long || v instanceof Integer || v instanceof Short || v instanceof Byte
                ? ((Number) v).longValue() : null;
    }

    public static Boolean asBoolean(Map<String, Object> m, String k) {
        Object v = m == null ? null : m.get(k);
        return v instanceof Boolean b ? b : null;
    }

    @SuppressWarnings("unchecked")
    public static Map<String, Object> asTable(Map<String, Object> m, String k) {
        Object v = m == null ? null : m.get(k);
        return v instanceof Map<?, ?> ? (Map<String, Object>) v : null;
    }

    public static List<String> asStringList(Map<String, Object> m, String k) {
        Object v = m == null ? null : m.get(k);
        if (!(v instanceof List<?> list)) return List.of();
        List<String> out = new ArrayList<>(list.size());
        for (Object item : list) {
            if (item instanceof String s) out.add(s);
        }
        return List.copyOf(out);
    }

    @SuppressWarnings("unchecked")
    public static List<Map<String, Object>> asTableArray(Map<String, Object> m, String k) {
        Object v = m == null ? null : m.get(k);
        if (!(v instanceof List<?> list)) return List.of();
        List<Map<String, Object>> out = new ArrayList<>();
        for (Object item : list) {
            if (item instanceof Map<?, ?> tbl) out.add((Map<String, Object>) tbl);
        }
        return out;
    }

    private static final String TOML_1_0_HINT =
            " (TOML 1.0.0 only; TOML 1.1.0 syntax such as multiline/trailing-comma inline tables, \\e/\\xHH escapes, or HH:MM times is not supported)";

    private static TomlParseResult parseStrict(String text) throws IOException {
        if (text == null) {
            throw new IOException("TOML input is null");
        }
        TomlParseResult result = Toml.parse(text, TomlVersion.V1_0_0);
        if (result.hasErrors()) {
            StringBuilder sb = new StringBuilder("Invalid TOML syntax:");
            for (TomlParseError err : result.errors()) {
                sb.append(' ').append(err).append(';');
            }
            sb.append(TOML_1_0_HINT);
            throw new IOException(sb.toString());
        }
        return result;
    }

    private static MutableTomlTable getOrReplaceTable(MutableTomlTable parent, String key) {
        List<String> path = List.of(key);
        if (parent.contains(path) && !parent.isTable(path)) {
            parent.remove(path);
        }
        return parent.getOrCreateTable(path);
    }

    private static void reconcileTableArrayById(
            MutableTomlTable doc,
            String key,
            List<Map<String, Object>> desired
    ) throws IOException {
        List<String> path = List.of(key);
        if (desired == null || desired.isEmpty()) {
            if (doc.contains(path)) {
                doc.remove(path);
            }
            return;
        }
        Map<String, Map<String, Object>> requested = new LinkedHashMap<>();
        for (Map<String, Object> item : desired) {
            String id = asString(item, "id");
            if (id == null || id.isBlank()) throw new IOException("Missing id in " + key);
            if (requested.put(id.trim(), item) != null) throw new IOException("Duplicate id in " + key + ": " + id);
        }
        if (doc.contains(path) && !doc.isArray(path)) doc.remove(path);
        MutableTomlArray existingArr = doc.getOrCreateArray(path);
        Map<String, MutableTomlTable> survivingById = new LinkedHashMap<>();
        for (int i = existingArr.size() - 1; i >= 0; i--) {
            MutableTomlTable row = existingArr.isTable(i) ? existingArr.getTable(i) : null;
            String id = row != null && row.get("id") instanceof String s ? s.trim() : null;
            if (!requested.containsKey(id)) {
                existingArr.remove(i);
            } else if (survivingById.put(id, row) != null) {
                throw new IOException("Duplicate existing id in " + key + ": " + id);
            }
        }
        // Keep the original array layout when survivors already form the requested prefix.
        int index = 0;
        for (var entry : requested.entrySet()) {
            MutableTomlTable row = survivingById.get(entry.getKey());
            if (row == null) {
                row = MutableTomlTable.create();
                populateFreshTable(row, entry.getValue());
            } else {
                for (var e : entry.getValue().entrySet()) setIfChanged(row, e.getKey(), e.getValue());
            }
            if (index < existingArr.size() && existingArr.getTable(index) != row) {
                while (existingArr.size() > index) existingArr.remove(existingArr.size() - 1);
            }
            if (index == existingArr.size()) existingArr.add(row);
            index++;
        }
    }

    private static void setIfChanged(MutableTomlTable table, String key, Object value) {
        List<String> path = List.of(key);
        if (table.contains(path)) {
            Object existing = toJavaValue(table.get(path));
            if (Objects.equals(existing, normalizeForCompare(value))) {
                return;
            }
        }
        table.set(path, toTomlValue(value));
    }

    private static void populateFreshTable(MutableTomlTable target, Map<String, Object> map) {
        if (map == null) return;
        // 1. Scalars and non-table arrays first (TOML section clarity).
        for (var e : map.entrySet()) {
            if (isTable(e.getValue()) || isTableArray(e.getValue())) continue;
            target.set(List.of(e.getKey()), toTomlValue(e.getValue()));
        }
        // 2. Nested [table] sections.
        for (var e : map.entrySet()) {
            if (isTable(e.getValue())) {
                @SuppressWarnings("unchecked")
                Map<String, Object> sub = (Map<String, Object>) e.getValue();
                MutableTomlTable child = target.getOrCreateTable(List.of(e.getKey()));
                populateFreshTable(child, sub);
            }
        }
        // 3. [[array_of_tables]] sections.
        for (var e : map.entrySet()) {
            if (isTableArray(e.getValue())) {
                @SuppressWarnings("unchecked")
                List<Map<String, Object>> items = (List<Map<String, Object>>) e.getValue();
                MutableTomlArray arr = target.getOrCreateArray(List.of(e.getKey()));
                for (Map<String, Object> item : items) {
                    MutableTomlTable row = MutableTomlTable.create();
                    populateFreshTable(row, item);
                    arr.add(row);
                }
            }
        }
    }

    private static Object toTomlValue(Object v) {
        if (v instanceof Boolean || v instanceof String || v instanceof Long || v instanceof Double
                || v instanceof LocalDate || v instanceof LocalTime || v instanceof LocalDateTime
                || v instanceof OffsetDateTime) {
            return v;
        }
        if (v instanceof Integer || v instanceof Short || v instanceof Byte) {
            return Long.valueOf(((Number) v).longValue());
        }
        if (v instanceof Float f) {
            return Double.valueOf(f.doubleValue());
        }
        if (v instanceof Collection<?> col) {
            MutableTomlArray arr = MutableTomlArray.create();
            for (Object item : col) {
                arr.add(toTomlValue(item));
            }
            return arr;
        }
        if (v instanceof Map<?, ?> map) {
            MutableTomlTable tbl = MutableTomlTable.create();
            @SuppressWarnings("unchecked")
            Map<String, Object> typed = (Map<String, Object>) map;
            populateFreshTable(tbl, typed);
            return tbl;
        }
        throw new IllegalArgumentException("Unsupported TOML value: " + v);
    }

    private static Object normalizeForCompare(Object v) {
        if (v instanceof Integer || v instanceof Short || v instanceof Byte) {
            return Long.valueOf(((Number) v).longValue());
        }
        if (v instanceof Float f) {
            return Double.valueOf(f.doubleValue());
        }
        if (v instanceof Collection<?> col) {
            List<Object> out = new ArrayList<>(col.size());
            for (Object item : col) {
                out.add(normalizeForCompare(item));
            }
            return out;
        }
        if (v instanceof Map<?, ?> map) {
            Map<String, Object> out = new LinkedHashMap<>();
            for (var e : map.entrySet()) {
                out.put(String.valueOf(e.getKey()), normalizeForCompare(e.getValue()));
            }
            return out;
        }
        return v;
    }

    private static Map<String, Object> toJavaMap(TomlTable table) {
        Map<String, Object> map = new LinkedHashMap<>();
        for (String key : table.keySet()) {
            map.put(key, toJavaValue(table.get(List.of(key))));
        }
        return map;
    }

    private static Object toJavaValue(Object v) {
        if (v instanceof TomlTable tbl) {
            return toJavaMap(tbl);
        }
        if (v instanceof TomlArray arr) {
            List<Object> list = new ArrayList<>(arr.size());
            for (int i = 0; i < arr.size(); i++) {
                list.add(toJavaValue(arr.get(i)));
            }
            return list;
        }
        return v;
    }

    private static boolean isTable(Object v) {
        return v instanceof Map<?, ?>;
    }

    private static boolean isTableArray(Object v) {
        if (!(v instanceof List<?> list) || list.isEmpty()) return false;
        return list.stream().allMatch(Map.class::isInstance);
    }
}
