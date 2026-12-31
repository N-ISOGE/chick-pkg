package chickpkg.pkg;

import chickpkg.crypto.PackageSigner;
import chickpkg.crypto.PackageSigner.SabunBinding;
import chickpkg.crypto.PackageSigner.SignedEnvelope;
import chickpkg.crypto.PackageSigner.SubpackageEntry;
import chickpkg.ipfs.PathSafety;
import chickpkg.json.JsonCodec;

import java.io.IOException;
import java.nio.file.Path;
import java.util.*;
import java.util.regex.Pattern;

/**
 * Pure 2-file package index ({@code chick-pkg-index.json}, {@code schemaVersion = 1}):
 * derived chart lookup, file descriptors used to reconstruct {@code files_digest},
 * {@code package_kind}, Stage 2 {@code [sabun]} / {@code [[subpackages]]} schema fields,
 * and the optional embedded {@code chick-pkg-sig-v4} signature envelope.
 */
public record ChickPkgIndex(
        int schemaVersion,
        String id,
        String version,
        String packageKind,
        SabunBinding sabun,
        List<SubpackageEntry> subpackages,
        List<ChartEntry> charts,
        List<FileEntry> files,
        SignedEnvelope signature
) {
    public static final String FILE_NAME = "chick-pkg-index.json";
    public static final int SCHEMA_VERSION = 1;
    private static final Pattern VERSION = Pattern.compile(
            "\\d+-(?:0?[1-9]|1[0-2])-(?:0?[1-9]|[12]\\d|3[01])(?:-[A-Za-z0-9._-]+)?");
    private static final Pattern MD5 = Pattern.compile("[0-9a-fA-F]{32}");
    private static final Pattern SHA256 = Pattern.compile("[0-9a-fA-F]{64}");

    public record ChartEntry(String path, String md5, String sha256, List<String> orgMd5) {
        public ChartEntry {
            orgMd5 = List.copyOf(orgMd5);
        }
    }

    public record FileEntry(String path, long fileSize, String sha256, ChickPkgManifest.Category category,
            boolean preserve) {}

    public ChickPkgIndex {
        packageKind = (packageKind == null || packageKind.isEmpty()) ? PackageSigner.DEFAULT_PACKAGE_KIND : packageKind;
        sabun = sabun == null ? SabunBinding.EMPTY : sabun;
        subpackages = subpackages == null ? List.of() : List.copyOf(subpackages);
        charts = List.copyOf(charts);
        files = List.copyOf(files);
    }

    public ChickPkgIndex(int schemaVersion, String id, String version,
            List<ChartEntry> charts, List<FileEntry> files) {
        this(schemaVersion, id, version, PackageSigner.DEFAULT_PACKAGE_KIND, SabunBinding.EMPTY,
                List.of(), charts, files, null);
    }

    public ChickPkgIndex withSignature(SignedEnvelope env) {
        return new ChickPkgIndex(schemaVersion, id, version, packageKind, sabun, subpackages, charts, files, env);
    }

    public static ChickPkgIndex parse(String jsonText) throws IOException {
        return fromMap(JsonCodec.parseObjectWithExactIntField(jsonText, "schemaVersion").object());
    }

    static ChickPkgIndex fromMap(Map<String, Object> root) throws IOException {
        if (!Long.valueOf(SCHEMA_VERSION).equals(JsonCodec.asLong(root, "schemaVersion")))
            throw new IOException("Unsupported package index schema");
        String id = JsonCodec.asString(root, "id");
        String version = JsonCodec.asString(root, "version");
        if (id == null || id.isBlank() || version == null || !version.isEmpty() && !VERSION.matcher(version).matches())
            throw new IOException("Invalid package index id or version");

        String packageKind = PackageSigner.DEFAULT_PACKAGE_KIND;
        if (root.containsKey("package_kind")) {
            if (!(root.get("package_kind") instanceof String pk)) {
                throw new IOException("Invalid package_kind in index");
            }
            packageKind = ChickPkgToml.PackageKind.parseExact(pk).wireValue();
        }

        SabunBinding sabun = SabunBinding.EMPTY;
        if (root.containsKey("sabun")) {
            if (!(root.get("sabun") instanceof Map<?, ?> rawSabun)) {
                throw new IOException("Invalid sabun object in index");
            }
            @SuppressWarnings("unchecked")
            Map<String, Object> sm = (Map<String, Object>) rawSabun;
            for (String k : List.of("base_id", "base_cid", "base_ipns", "base_public_key", "overlay_mode")) {
                if (!(sm.getOrDefault(k, "") instanceof String)) {
                    throw new IOException("Invalid index sabun." + k);
                }
            }
            sabun = new SabunBinding(
                    (String) sm.getOrDefault("base_id", ""),
                    (String) sm.getOrDefault("base_cid", ""),
                    (String) sm.getOrDefault("base_ipns", ""),
                    (String) sm.getOrDefault("base_public_key", ""),
                    (String) sm.getOrDefault("overlay_mode", "")
            );
        }

        var subpackages = new ArrayList<SubpackageEntry>();
        if (root.containsKey("subpackages")) {
            for (Object item : list(root.get("subpackages"), "subpackages")) {
                if (!(item instanceof Map<?, ?> raw)) throw new IOException("Invalid index subpackage");
                @SuppressWarnings("unchecked")
                Map<String, Object> sm = (Map<String, Object>) raw;
                if (!(sm.get("id") instanceof String subId) || subId.isBlank()
                        || !(sm.get("path") instanceof String subPath) || subPath.isBlank()) {
                    throw new IOException("Invalid index subpackage id or path");
                }
                for (String k : List.of("cid", "ipns", "public_key")) {
                    if (!(sm.getOrDefault(k, "") instanceof String)) throw new IOException("Invalid index subpackage " + k);
                }
                boolean required = true;
                if (sm.containsKey("required")) {
                    if (!(sm.get("required") instanceof Boolean b)) throw new IOException("Invalid index subpackage required");
                    required = b;
                }
                subpackages.add(new SubpackageEntry(subId, subPath,
                        (String) sm.getOrDefault("cid", ""),
                        (String) sm.getOrDefault("ipns", ""),
                        (String) sm.getOrDefault("public_key", ""),
                        required));
            }
        }

        var files = new LinkedHashMap<String, FileEntry>();
        for (Object raw : list(root.get("files"), "files")) {
            var file = parseFile(raw, false);
            if (files.put(file.path(), file) != null) throw new IOException("Duplicate index path: " + file.path());
        }
        // TOML participates in files_digest, but reserved metadata cannot be supplied as payload paths.
        if (root.containsKey("toml")) files.put(ChickPkgToml.FILE_NAME, parseFile(root.get("toml"), true));
        PathSafety.checkCaseCollisions(files.keySet());

        var charts = new ArrayList<ChartEntry>();
        var seen = new HashSet<String>();
        for (Object item : list(root.getOrDefault("charts", List.of()), "charts")) {
            if (!(item instanceof Map<?, ?> chart) || !(chart.get("path") instanceof String path)
                    || !PathSafety.isChartPath(path) || !seen.add(path))
                throw new IOException("Invalid or duplicate chart path");
            FileEntry file = files.get(path);
            String sha = hex(chart.get("sha256"), SHA256);
            if (file == null || file.category() != ChickPkgManifest.Category.CHART || !file.sha256().equals(sha))
                throw new IOException("Chart disagrees with indexed file: " + path);
            var org = new ArrayList<String>();
            if (chart.containsKey("org_md5")) {
                for (Object value : list(chart.get("org_md5"), "org_md5")) org.add(hex(value, MD5));
            }
            charts.add(new ChartEntry(path, hex(chart.get("md5"), MD5), sha, org));
        }

        SignedEnvelope signature = null;
        if (root.containsKey("signature")) {
            Object rawSig = root.get("signature");
            if (rawSig != null) {
                if (!(rawSig instanceof Map<?, ?> sigMap)) {
                    throw new IOException("Invalid embedded signature object in index");
                }
                @SuppressWarnings("unchecked")
                Map<String, Object> typedSig = (Map<String, Object>) sigMap;
                signature = PackageSigner.parseEnvelopeMap(typedSig);
            }
        }

        return new ChickPkgIndex(SCHEMA_VERSION, id, version, packageKind, sabun, subpackages,
                charts, List.copyOf(files.values()), signature);
    }

    private static List<?> list(Object value, String field) throws IOException {
        if (value instanceof List<?> items) return items;
        throw new IOException("Invalid index list: " + field);
    }

    private static String hex(Object value, Pattern format) throws IOException {
        if (value instanceof String s && format.matcher(s).matches()) return s.toLowerCase(Locale.ROOT);
        throw new IOException("Invalid index hash");
    }

    private static FileEntry parseFile(Object raw, boolean toml) throws IOException {
        if (!(raw instanceof Map<?, ?> file) || !(file.get("path") instanceof String path)
                || !(file.get("fileSize") instanceof Long size) || size < 0
                || !(file.get("preserve") instanceof Boolean preserve)
                || !(file.get("category") instanceof String category))
            throw new IOException("Invalid package index file");
        if (!path.equals(PathSafety.normalizeRelativePath(path))
                || (toml ? !ChickPkgToml.FILE_NAME.equals(path) : PathSafety.isReservedMetadataPath(path)))
            throw new IOException("Reserved or non-normalized index path: " + path);
        var kind = ChickPkgManifest.Category.parse(category);
        if (!kind.wireValue().equalsIgnoreCase(category) || toml && kind == ChickPkgManifest.Category.CHART)
            throw new IOException("Invalid category for " + path);
        return new FileEntry(path, size, hex(file.get("sha256"), SHA256), kind, preserve);
    }

    public static ChickPkgIndex fromScan(BgaClassifier.ScanResult scan, Path packageDir) throws IOException {
        var meta = scan.metadata();
        var originalHashes = new ArrayList<String>();
        for (String hash : meta.sabunTargetOrgMd5) originalHashes.add(hex(hash, MD5));
        var files = new ArrayList<FileEntry>();
        var charts = new ArrayList<ChartEntry>();
        FileEntry toml = null;
        for (var f : scan.files().values()) {
            var entry = new FileEntry(f.path(), f.fileSize(), f.sha256(), f.category(), f.preserve());
            if (ChickPkgToml.FILE_NAME.equals(f.path())) toml = entry;
            else files.add(entry);
            if (f.category() == ChickPkgManifest.Category.CHART) {
                if (!PathSafety.isChartPath(f.path())) throw new IOException("Invalid chart path: " + f.path());
                String md5 = PackageService.md5OfFile(PathSafety.resolveContained(packageDir, f.path()));
                if (md5 == null) throw new IOException("Cannot read chart: " + f.path());
                charts.add(new ChartEntry(f.path(), md5, f.sha256(), originalHashes));
            }
        }
        if (toml != null) files.add(toml);
        return new ChickPkgIndex(SCHEMA_VERSION, meta.id, meta.version, meta.packageKind.wireValue(),
                meta.sabunBinding, meta.subpackages, charts, files, null);
    }

    public Map<String, ChickPkgManifest.FileEntry> toManifestFiles() {
        var result = new LinkedHashMap<String, ChickPkgManifest.FileEntry>();
        for (var f : files) {
            result.put(f.path(), new ChickPkgManifest.FileEntry(
                    f.path(), f.fileSize(), f.sha256(), f.category(), f.preserve()));
        }
        return result;
    }

    public Map<String, Object> toMap() {
        var root = new LinkedHashMap<String, Object>();
        root.put("schemaVersion", schemaVersion);
        root.put("id", id);
        root.put("version", version);
        root.put("package_kind", packageKind);
        if (!sabun.isEmpty()) root.put("sabun", sabun.toMap());
        if (!subpackages.isEmpty()) {
            var subs = new ArrayList<Map<String, Object>>();
            for (var s : subpackages.stream().sorted(Comparator.comparing(SubpackageEntry::id, String::compareTo)).toList()) {
                subs.add(s.toMap());
            }
            root.put("subpackages", subs);
        }
        var chartList = new ArrayList<Map<String, Object>>();
        for (var c : charts.stream().sorted(Comparator.comparing(ChartEntry::path, String::compareTo)).toList()) {
            var item = new LinkedHashMap<String, Object>();
            item.put("path", c.path());
            item.put("md5", c.md5());
            item.put("sha256", c.sha256());
            if (!c.orgMd5().isEmpty()) item.put("org_md5", c.orgMd5());
            chartList.add(item);
        }
        root.put("charts", chartList);
        var payload = new ArrayList<Map<String, Object>>();
        for (var f : files.stream().sorted(Comparator.comparing(FileEntry::path, String::compareTo)).toList()) {
            var item = new LinkedHashMap<String, Object>();
            item.put("path", f.path());
            item.put("fileSize", f.fileSize());
            item.put("sha256", f.sha256());
            item.put("category", f.category().wireValue());
            item.put("preserve", f.preserve());
            if (ChickPkgToml.FILE_NAME.equals(f.path())) root.put("toml", item);
            else payload.add(item);
        }
        root.put("files", payload);
        if (signature != null) root.put("signature", signature.toMap());
        return root;
    }

    public String toJson() {
        return JsonCodec.stringifyPretty(toMap());
    }
}
