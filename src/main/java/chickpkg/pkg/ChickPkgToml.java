package chickpkg.pkg;

import chickpkg.crypto.PackageSigner;
import chickpkg.crypto.PackageSigner.SabunBinding;
import chickpkg.crypto.KeyScope;
import chickpkg.crypto.PackageSigner.SubpackageEntry;
import chickpkg.crypto.PublisherKeyCodec;
import chickpkg.ipfs.KuboClient;
import chickpkg.ipfs.PathSafety;
import chickpkg.toml.TomlCodec;

import java.io.IOException;
import java.util.*;
import java.util.regex.Pattern;

/**
 * Human-authored package metadata (./chick-pkg.toml, schema = 1).
 * Minimal ~7-line package root definition with optional [bga], [preserve], [sabun],
 * [ignore], and [[subpackages]] compositional extensions.
 */
public final class ChickPkgToml {
    public static final int SCHEMA_VERSION = 1;
    public static final String FILE_NAME = "chick-pkg.toml";
    static final Pattern ID_PATTERN = Pattern.compile("[a-z0-9][a-z0-9-]{0,63}");
    private static final Pattern VERSION_PATTERN = Pattern.compile("\\d+-(\\d{1,2})-(\\d{1,2})(?:-[A-Za-z0-9._-]+)?");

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
    public final String packageKind;
    public final SabunBinding sabunBinding;
    public final List<String> sabunTargetOrgSha256;

    private ChickPkgToml(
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
            String packageKind, SabunBinding sabunBinding, List<String> orgSha256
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
        this.packageKind = packageKind;
        this.sabunBinding = sabunBinding;
        this.sabunTargetOrgSha256 = List.copyOf(orgSha256);
    }

    public static ChickPkgToml parse(String tomlText) throws IOException {
        if (tomlText == null || tomlText.startsWith("\ufeff")) throw new IOException("Invalid chick-pkg.toml");
        Map<String, Object> root = TomlCodec.parse(tomlText);
        keys(root, "", "schema", "id", "name", "version", "package_kind", "authors", "event",
                "preserve_stagefile", "absorb_nested", "key_scope", "bga", "preserve", "ignore", "sabun",
                "subpackages", "etc");
        keys(table(root, "bga"), "bga.", "include", "exclude");
        keys(table(root, "ignore"), "ignore.", "patterns");
        keys(table(root, "preserve"), "preserve.", "paths");
        for (var entry : table(root, "etc").entrySet()) {
            if (entry.getKey().isBlank() || !(entry.getValue() instanceof Map<?, ?>))
                throw new IOException("Expected namespace table: etc." + entry.getKey());
        }
        Object schema = root.get("schema");
        if (!Long.valueOf(SCHEMA_VERSION).equals(schema)) {
            throw new IOException("Unsupported chick-pkg.toml schema: " + schema);
        }
        String id = field(root, "id", String.class, null);
        if (id == null || !ID_PATTERN.matcher(id).matches()) {
            throw new IOException("Invalid chick-pkg.toml id (expected lowercase [a-z0-9-]): " + id);
        }
        String rawName = field(root, "name", String.class, null);
        String name = PathSafety.validatePackageName(rawName == null || rawName.isBlank() ? id : rawName);

        String version = field(root, "version", String.class, "");
        validateVersion(version);
        String kind = field(root, "package_kind", String.class, "pack");
        validateKind(kind);

        List<String> authors = strings(root, null, "authors");
        String event = field(root, "event", String.class, "");
        boolean preserveStagefile = field(root, "preserve_stagefile", Boolean.class, true);
        boolean absorbNested = field(root, "absorb_nested", Boolean.class, false);
        String scope = field(root, "key_scope", String.class, null);
        if (scope != null && !"publisher".equals(scope))
            throw new IOException("Invalid key_scope: Package signing requires an offline publisher key");
        KeyScope keyScope = scope == null ? null : KeyScope.publisher;

        List<String> bgaInclude = strings(root, "bga", "include");
        List<String> bgaExclude = strings(root, "bga", "exclude");
        List<String> preservePaths = strings(root, "preserve", "paths");
        List<String> orgMd5 = strings(root, "sabun", "org_md5");
        List<String> ignorePatterns = strings(root, "ignore", "patterns");
        GlobMatcher.compile("[bga].include", bgaInclude);
        GlobMatcher.compile("[bga].exclude", bgaExclude);
        GlobMatcher.compile("[ignore].patterns", ignorePatterns);
        GlobMatcher.compile("[preserve].paths", preservePaths);
        List<String> orgSha256 = strings(root, "sabun", "org_sha256");
        for (String md5 : orgMd5) if (!md5.matches("[a-f0-9]{32}")) throw new IOException("Invalid sabun.org_md5");
        for (String sha : orgSha256) if (!sha.matches("[a-f0-9]{64}")) throw new IOException("Invalid sabun.org_sha256");
        return new ChickPkgToml(SCHEMA_VERSION, id, name, version, authors, event,
                preserveStagefile, absorbNested, keyScope, bgaInclude, bgaExclude, preservePaths,
                orgMd5, ignorePatterns, parseSubpackages(root, false), kind, parseSabun(root, false), orgSha256);
    }

    static void validateVersion(String version) throws IOException {
        var date = VERSION_PATTERN.matcher(version);
        if (!date.matches()) throw new IOException("Invalid chick-pkg.toml version: " + version);
        try {
            int year = Integer.parseInt(version.substring(0, version.indexOf('-')));
            java.time.LocalDate.of(year, Integer.parseInt(date.group(1)), Integer.parseInt(date.group(2)));
        } catch (java.time.DateTimeException | NumberFormatException e) {
            throw new IOException("Invalid chick-pkg.toml version: " + version, e);
        }
    }

    static void validateKind(String kind) throws IOException {
        if (kind == null || !Set.of("pack", "sabun", "collection").contains(kind))
            throw new IOException("Invalid package_kind: " + kind);
    }

    static void keys(Map<?, ?> map, String prefix, String... allowed) throws IOException {
        Set<String> known = Set.of(allowed);
        for (var key : map.keySet()) if (!known.contains(key)) throw new IOException("Unknown key: " + prefix + key);
    }

    @SuppressWarnings("unchecked")
    static Map<String, Object> table(Map<String, Object> root, String key) throws IOException {
        if (!root.containsKey(key)) return Map.of();
        if (!(root.get(key) instanceof Map<?, ?> m)) throw new IOException(key + " must be a table");
        return (Map<String, Object>) m;
    }

    private static String selector(Map<String, Object> m, String key) throws IOException {
        if (!m.containsKey(key)) return "";
        String value = field(m, key, String.class, "");
        if (value.isBlank()) throw new IOException("Empty " + key);
        return value;
    }

    /** Resolves an omitted format, so the TOML, the index and the signed payload all carry one explicit value. */
    private static String keyFormat(Map<String, Object> m, String keyField, String key) throws IOException {
        String format = selector(m, keyField + "_format");
        if (key.isEmpty()) {
            if (!format.isEmpty()) throw new IOException(keyField + "_format requires " + keyField);
            return "";
        }
        return format.isEmpty() ? PublisherKeyCodec.DEFAULT_FORMAT : format;
    }

    private static void validateSelectors(String cid, String ipns, String key, String format) throws IOException {
        if (!cid.isEmpty()) {
            if (!ipns.isEmpty() || !key.isEmpty() || !KuboClient.isValidCid(cid))
                throw new IOException("Invalid or conflicting cid");
        } else if (!ipns.isEmpty() || !key.isEmpty()) {
            if (ipns.isEmpty() || key.isEmpty()) throw new IOException("Both ipns and publisher_key are required");
            PackageSigner.validateKeyPair(key, format, ipns);
        }
    }

    static SabunBinding parseSabun(Map<String, Object> root, boolean index) throws IOException {
        if (!root.containsKey("sabun")) return SabunBinding.EMPTY;
        var m = table(root, "sabun");
        if (index) keys(m, "sabun.", "base_id", "base_cid", "base_ipns", "base_publisher_key",
                "base_publisher_key_format", "overlay_mode");
        else keys(m, "sabun.", "base_id", "base_cid", "base_ipns", "base_publisher_key",
                "base_publisher_key_format", "overlay_mode", "org_md5", "org_sha256");
        if (!index && Set.of("org_md5", "org_sha256").containsAll(m.keySet())) {
            if (strings(root, "sabun", "org_md5").isEmpty() && strings(root, "sabun", "org_sha256").isEmpty())
                throw new IOException("Empty [sabun]: declare org_md5, org_sha256 or a base package");
            return SabunBinding.EMPTY;
        }
        String id = selector(m, "base_id");
        if (!ID_PATTERN.matcher(id).matches()) throw new IOException("Invalid sabun.base_id");
        String cid = selector(m, "base_cid");
        String ipns = selector(m, "base_ipns");
        String key = selector(m, "base_publisher_key");
        String format = keyFormat(m, "base_publisher_key", key);
        validateSelectors(cid, ipns, key, format);
        String mode = field(m, "overlay_mode", String.class, index ? "" : "add_only");
        if (!Set.of("add_only", "override").contains(mode)) throw new IOException("Invalid sabun.overlay_mode");
        return new SabunBinding(id, cid, ipns, key, format, mode);
    }

    static List<SubpackageEntry> parseSubpackages(Map<String, Object> root, boolean index) throws IOException {
        List<SubpackageEntry> subpackages = new ArrayList<>();
        if (root.containsKey("subpackages")) {
            if (!(root.get("subpackages") instanceof List<?> list) || index && list.isEmpty())
                throw new IOException("Expected [[subpackages]] table array");
            Set<String> seenIds = new HashSet<>();
            List<String> paths = new ArrayList<>();
            for (Object item : list) {
                if (!(item instanceof Map<?, ?> m)) {
                    throw new IOException("Invalid [[subpackages]] entry");
                }
                @SuppressWarnings("unchecked")
                Map<String, Object> sm = (Map<String, Object>) m;
                keys(sm, "subpackages[" + subpackages.size() + "].", "id", "path", "cid", "ipns",
                        "publisher_key", "publisher_key_format", "required");
                String subId = field(sm, "id", String.class, "");
                if (!ID_PATTERN.matcher(subId).matches()) {
                    throw new IOException("Invalid subpackage id: " + subId);
                }
                if (index && (!sm.containsKey("required") || !sm.containsKey("path")))
                    throw new IOException("Incomplete subpackage: " + subId);
                String rawPath = field(sm, "path", String.class, subId);
                String subPath = PathSafety.normalizeRelativePath(rawPath);
                if (PathSafety.isReservedMetadataPath(subPath)) {
                    throw new IOException("Subpackage path must not use reserved metadata name: " + subPath);
                }
                String subCid = selector(sm, "cid");
                String subIpns = selector(sm, "ipns");
                String subKey = selector(sm, "publisher_key");
                String subFormat = keyFormat(sm, "publisher_key", subKey);
                validateSelectors(subCid, subIpns, subKey, subFormat);
                if (!seenIds.add(subId)) {
                    throw new IOException("Duplicate subpackage id: " + subId);
                }
                paths.add(subPath);
                subpackages.add(new SubpackageEntry(subId, subPath, subCid, subIpns, subKey, subFormat,
                        field(sm, "required", Boolean.class, true)));
            }
            PathSafety.checkCaseCollisions(paths);
        }
        return List.copyOf(subpackages);
    }

    public boolean hasUnresolvedSubpackages() {
        return subpackages.stream().anyMatch(ref -> !ref.isPinned() && !ref.isDynamic());
    }

    public boolean hasUnresolvedBase() {
        return !sabunBinding.isEmpty() && sabunBinding.baseCid().isEmpty() && sabunBinding.baseIpns().isEmpty();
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
}
