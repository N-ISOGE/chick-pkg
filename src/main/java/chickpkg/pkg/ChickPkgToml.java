package chickpkg.pkg;

import chickpkg.crypto.ChickPkgKeyStore;
import chickpkg.crypto.KeyScope;
import chickpkg.crypto.PackageSigner.SubpackageEntry;
import chickpkg.ipfs.KuboClient;
import chickpkg.ipfs.PathSafety;
import chickpkg.toml.TomlCodec;

import java.io.IOException;
import java.util.*;
import java.util.regex.Pattern;

/**
 * Human-authored package metadata ({@code ./chick-pkg.toml}, {@code schema = 1}).
 *
 * <p><b>Official packaging target boundary:</b> {@code chick-pkg} packages BMS leaf-chart-based
 * content only (single songs, multi-song packs, and future Stage 2 composite packs / sabun diffs).
 * It is NOT a general-purpose distribution format for executables or arbitrary archives.
 *
 * <p><b>Extension policy:</b> Only the reserved user/tool extension namespace {@code [x.<namespace>]}
 * is permitted for custom tables (passed through unvalidated and preserved across lossless edits).
 * All other undefined top-level keys and tables are rejected fail-closed.
 */
public final class ChickPkgToml {
    public static final int SCHEMA_VERSION = 1;
    public static final String FILE_NAME = "chick-pkg.toml";
    private static final Pattern ID_PATTERN = Pattern.compile("[a-z0-9][a-z0-9-]{0,63}");
    private static final Pattern VERSION_PATTERN = Pattern.compile("\\d+-(\\d{1,2})-(\\d{1,2})(?:-[A-Za-z0-9._-]+)?");
    private static final Set<String> ALLOWED_TOP_LEVEL_KEYS = Set.of(
            "schema", "id", "name", "version", "authors", "event",
            "preserve_stagefile", "absorb_nested", "key_scope",
            "bga", "preserve", "sabun", "ignore", "subpackages", "x"
    );

    public final int schema;
    public final String id;
    public final String name;
    public final String version;
    public final List<String> authors;
    public final String event;
    public final boolean preserveStagefile;
    public final boolean absorbNested;
    /** Nullable when omitted in chick-pkg.toml so signing inherits the selected key's scope. */
    public final KeyScope keyScope;
    public final List<String> bgaIncludeGlobs;
    public final List<String> bgaExcludeGlobs;
    public final List<String> preserveGlobs;
    public final List<String> sabunTargetOrgMd5;
    public final List<String> ignorePatterns;
    public final List<SubpackageEntry> subpackages;
    /** Unvalidated user/tool extension tables under {@code [x.<namespace>]}. */
    public final Map<String, Map<String, Object>> extensions;

    public ChickPkgToml(
            int schema,
            String id,
            String name,
            String version,
            List<String> authors,
            String event,
            boolean preserveStagefile,
            List<String> bgaIncludeGlobs,
            List<String> bgaExcludeGlobs,
            List<String> preserveGlobs,
            List<String> sabunTargetOrgMd5
    ) {
        this(schema, id, name, version, authors, event, preserveStagefile, false, null,
                bgaIncludeGlobs, bgaExcludeGlobs, preserveGlobs, sabunTargetOrgMd5, List.of(), List.of(), Map.of());
    }

    public ChickPkgToml(
            int schema,
            String id,
            String name,
            String version,
            List<String> authors,
            String event,
            boolean preserveStagefile,
            boolean absorbNested,
            KeyScope keyScope,
            List<String> bgaIncludeGlobs,
            List<String> bgaExcludeGlobs,
            List<String> preserveGlobs,
            List<String> sabunTargetOrgMd5,
            List<String> ignorePatterns,
            List<SubpackageEntry> subpackages
    ) {
        this(schema, id, name, version, authors, event, preserveStagefile, absorbNested, keyScope,
                bgaIncludeGlobs, bgaExcludeGlobs, preserveGlobs, sabunTargetOrgMd5, ignorePatterns, subpackages, Map.of());
    }

    public ChickPkgToml(
            int schema,
            String id,
            String name,
            String version,
            List<String> authors,
            String event,
            boolean preserveStagefile,
            boolean absorbNested,
            KeyScope keyScope,
            List<String> bgaIncludeGlobs,
            List<String> bgaExcludeGlobs,
            List<String> preserveGlobs,
            List<String> sabunTargetOrgMd5,
            List<String> ignorePatterns,
            List<SubpackageEntry> subpackages,
            Map<String, Map<String, Object>> extensions
    ) {
        this.schema = schema;
        this.id = id;
        this.name = name;
        this.version = version;
        this.authors = List.copyOf(authors);
        this.event = event;
        this.preserveStagefile = preserveStagefile;
        this.absorbNested = absorbNested;
        this.keyScope = keyScope;
        this.bgaIncludeGlobs = List.copyOf(bgaIncludeGlobs);
        this.bgaExcludeGlobs = List.copyOf(bgaExcludeGlobs);
        this.preserveGlobs = List.copyOf(preserveGlobs);
        this.sabunTargetOrgMd5 = List.copyOf(sabunTargetOrgMd5);
        this.ignorePatterns = List.copyOf(ignorePatterns);
        this.subpackages = List.copyOf(subpackages);
        Map<String, Map<String, Object>> extCopy = new LinkedHashMap<>();
        if (extensions != null) {
            extensions.forEach((k, v) -> extCopy.put(k, Collections.unmodifiableMap(new LinkedHashMap<>(v))));
        }
        this.extensions = Collections.unmodifiableMap(extCopy);
    }

    public static ChickPkgToml parse(String tomlText) throws IOException {
        Map<String, Object> root = TomlCodec.parse(tomlText);
        Object schema = root.get("schema");
        if (!Long.valueOf(SCHEMA_VERSION).equals(schema)) {
            throw new IOException("Unsupported chick-pkg.toml schema: " + schema);
        }
        for (String key : root.keySet()) {
            if (!ALLOWED_TOP_LEVEL_KEYS.contains(key)) {
                throw new IOException("Unknown top-level key in chick-pkg.toml: " + key);
            }
        }
        Map<String, Map<String, Object>> extensions = parseExtensions(root);
        String id = field(root, "id", String.class, null);
        if (id == null || !ID_PATTERN.matcher(id).matches()) {
            throw new IOException("Invalid chick-pkg.toml id (expected lowercase [a-z0-9-]): " + id);
        }
        String rawName = field(root, "name", String.class, null);
        String name = PathSafety.validatePackageName(rawName == null || rawName.isBlank() ? id : rawName);

        String version = field(root, "version", String.class, "");
        var date = VERSION_PATTERN.matcher(version);
        if (!version.isEmpty() && (!date.matches() || !inRange(date.group(1), 12) || !inRange(date.group(2), 31))) {
            throw new IOException("Invalid chick-pkg.toml version (expected <year>-<month>-<day>-<tag> or <year>-<month>-<day>): " + version);
        }

        List<String> authors = strings(root, null, "authors");
        String event = field(root, "event", String.class, "");
        boolean preserveStagefile = field(root, "preserve_stagefile", Boolean.class, true);
        boolean absorbNested = field(root, "absorb_nested", Boolean.class, false);
        String scope = field(root, "key_scope", String.class, null);
        KeyScope keyScope = KeyScope.parseOptional(scope);
        if (scope != null && (keyScope == null || !scope.equals(keyScope.wireValue())))
            throw new IOException("Invalid key_scope: " + scope);

        List<String> bgaInclude = strings(root, "bga", "include");
        List<String> bgaExclude = strings(root, "bga", "exclude");
        List<String> preservePaths = strings(root, "preserve", "paths");
        List<String> orgMd5 = strings(root, "sabun", "org_md5");
        List<String> ignorePatterns = strings(root, "ignore", "patterns");
        if (root.get("ignore") instanceof Map<?, ?> ignore && !Set.of("patterns").containsAll(ignore.keySet()))
            throw new IOException("Only [ignore].patterns is supported");

        List<SubpackageEntry> subpackages = new ArrayList<>();
        Object rawSubs = root.get("subpackages");
        if (rawSubs != null && !(rawSubs instanceof List<?>))
            throw new IOException("Expected [[subpackages]] table array");
        if (rawSubs instanceof List<?> list) {
            Set<String> seenIds = new HashSet<>();
            List<String> paths = new ArrayList<>();
            for (Object item : list) {
                if (!(item instanceof Map<?, ?> m)) {
                    throw new IOException("Invalid [[subpackages]] entry");
                }
                @SuppressWarnings("unchecked")
                Map<String, Object> sm = (Map<String, Object>) m;
                String subId = field(sm, "id", String.class, "").trim();
                if (!ID_PATTERN.matcher(subId).matches()) {
                    throw new IOException("Invalid subpackage id: " + subId);
                }
                String rawPath = field(sm, "path", String.class, subId).trim();
                String subPath = PathSafety.normalizeRelativePath(rawPath);
                if (PathSafety.isReservedMetadataPath(subPath)) {
                    throw new IOException("Subpackage path must not use reserved metadata name: " + subPath);
                }
                String subCid = field(sm, "cid", String.class, "").trim();
                String subIpns = field(sm, "ipns", String.class, "").trim();
                String subPub = field(sm, "public_key", String.class, "").trim();
                if (!subCid.isEmpty() && (!subIpns.isEmpty() || !subPub.isEmpty())) {
                    throw new IOException("Subpackage '" + subId + "' must specify either fixed cid or dynamic ipns/public_key, not both");
                }
                if (!subCid.isEmpty() && !KuboClient.isValidCid(subCid)) {
                    throw new IOException("Invalid subpackage cid: " + subCid);
                }
                if (!subIpns.isEmpty()) {
                    validateNoControlOrPipe(subIpns, "subpackage ipns");
                    ChickPkgKeyStore.rawPublicKeyFromIpnsId(subIpns);
                }
                if (!subPub.isEmpty()) {
                    validateNoControlOrPipe(subPub, "subpackage public_key");
                    byte[] decodedPub;
                    try {
                        decodedPub = Base64.getDecoder().decode(subPub);
                    } catch (IllegalArgumentException e) {
                        throw new IOException("Invalid base64 subpackage public_key", e);
                    }
                    if (decodedPub.length != 32) {
                        throw new IOException("Subpackage public_key must decode to 32 bytes");
                    }
                }
                if (!seenIds.add(subId)) {
                    throw new IOException("Duplicate subpackage id: " + subId);
                }
                paths.add(subPath);
                subpackages.add(new SubpackageEntry(subId, subPath, subCid, subIpns, subPub));
            }
            PathSafety.checkCaseCollisions(paths);
        }

        return new ChickPkgToml(
                SCHEMA_VERSION, id, name, version, authors, event,
                preserveStagefile, absorbNested, keyScope,
                bgaInclude, bgaExclude, preservePaths, orgMd5, ignorePatterns, subpackages, extensions
        );
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Map<String, Object>> parseExtensions(Map<String, Object> root) throws IOException {
        if (!root.containsKey("x")) return Map.of();
        Object rawX = root.get("x");
        if (!(rawX instanceof Map<?, ?> xMap)) {
            throw new IOException("Extension namespace [x] must be a table");
        }
        Map<String, Map<String, Object>> result = new LinkedHashMap<>();
        for (var entry : xMap.entrySet()) {
            String ns = String.valueOf(entry.getKey());
            if (!(entry.getValue() instanceof Map<?, ?> nsTable)) {
                throw new IOException("Extension entries under [x] must be namespaced tables ([x.<namespace>]): " + ns);
            }
            result.put(ns, (Map<String, Object>) nsTable);
        }
        return result;
    }

    public boolean hasUnresolvedSubpackages() {
        return subpackages.stream().anyMatch(ref -> !ref.isPinned() && !ref.isDynamic());
    }

    private static boolean inRange(String value, int max) {
        int n = Integer.parseInt(value);
        return n >= 1 && n <= max;
    }

    private static <T> T field(Map<String, Object> map, String key, Class<T> type, T fallback) throws IOException {
        if (!map.containsKey(key)) return fallback;
        if (!type.isInstance(map.get(key))) throw new IOException(key + " must be a " + type.getSimpleName());
        return type.cast(map.get(key));
    }

    private static List<String> strings(Map<String, Object> root, String table, String key) throws IOException {
        Map<?, ?> values = root;
        if (table != null) {
            if (!root.containsKey(table)) return List.of();
            if (!(root.get(table) instanceof Map<?, ?> nested)) throw new IOException(table + " must be a table");
            values = nested;
        }
        if (!values.containsKey(key)) return List.of();
        if (!(values.get(key) instanceof List<?> list) || !list.stream().allMatch(String.class::isInstance))
            throw new IOException((table == null ? "" : "[" + table + "].") + key + " must be an array of strings");
        return list.stream().map(String.class::cast).toList();
    }

    private static void validateNoControlOrPipe(String value, String label) throws IOException {
        for (int i = 0; i < value.length(); i++) {
            char c = value.charAt(i);
            if (c < 0x20 || c == 0x7F || c == '|' || Character.isWhitespace(c)) {
                throw new IOException("Invalid control, whitespace, or pipe character in " + label);
            }
        }
    }
}
