package chickpkg.pkg;

import chickpkg.crypto.PackageSigner;
import chickpkg.ipfs.PathSafety;
import chickpkg.json.JsonCodec;

import java.io.IOException;
import java.nio.file.Path;
import java.util.*;
import java.util.regex.Pattern;

/**
 * Single strict parser and serializer for {@code chick-pkg-index.json} ({@code schemaVersion = 1}):
 * derived chart lookup, file descriptors used to reconstruct {@code files_digest}, resource limits,
 * and optional embedded Ed25519 {@code signature} envelope.
 */
public record ChickPkgIndex(int schemaVersion, String id, String version,
        List<ChartEntry> charts, List<ChickPkgManifest.FileEntry> files,
        PackageSigner.SignedEnvelope signature) {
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

    public ChickPkgIndex {
        charts = List.copyOf(charts);
        files = List.copyOf(files);
    }

    public ChickPkgIndex(int schemaVersion, String id, String version,
            List<ChartEntry> charts, List<ChickPkgManifest.FileEntry> files) {
        this(schemaVersion, id, version, charts, files, null);
    }

    public ChickPkgIndex withSignature(PackageSigner.SignedEnvelope envelope) {
        return new ChickPkgIndex(schemaVersion, id, version, charts, files, envelope);
    }

    public static ChickPkgIndex parse(String jsonText) throws IOException {
        return parse(jsonText, ChickPkgManifest.Limits.DEFAULT);
    }

    public static ChickPkgIndex parse(String jsonText, ChickPkgManifest.Limits limits) throws IOException {
        Map<String, Object> root;
        try {
            root = JsonCodec.parseObject(jsonText);
        } catch (IllegalArgumentException e) {
            throw new IOException("Malformed " + FILE_NAME + ": " + e.getMessage(), e);
        }
        return fromMap(root, limits);
    }

    static ChickPkgIndex fromMap(Map<String, Object> root) throws IOException {
        return fromMap(root, ChickPkgManifest.Limits.DEFAULT);
    }

    static ChickPkgIndex fromMap(Map<String, Object> root, ChickPkgManifest.Limits limits) throws IOException {
        if (root == null) throw new IOException("Missing package index object");
        Object rawSchema = root.get("schemaVersion");
        if (!(rawSchema instanceof Long schema) || schema != SCHEMA_VERSION)
            throw new IOException("Unsupported package index schema: " + rawSchema);
        String id = JsonCodec.asString(root, "id");
        String version = JsonCodec.asString(root, "version");
        if (id == null || id.isBlank() || version == null || !version.isEmpty() && !VERSION.matcher(version).matches())
            throw new IOException("Invalid package index id or version");

        ChickPkgManifest.Limits effectiveLimits = limits == null ? ChickPkgManifest.Limits.DEFAULT : limits;
        var rawFiles = list(root.get("files"), "files");
        int totalEntries = rawFiles.size() + (root.containsKey("toml") ? 1 : 0);
        if (totalEntries > effectiveLimits.maxEntries())
            throw new IOException("Index exceeds entry limit (" + effectiveLimits.maxEntries() + "): " + totalEntries);

        var files = new LinkedHashMap<String, ChickPkgManifest.FileEntry>();
        long totalBytes = 0L;
        for (Object raw : rawFiles) {
            var file = parseFile(raw, false, effectiveLimits);
            totalBytes = checkedAddSize(totalBytes, file.fileSize(), effectiveLimits, file.path());
            if (files.put(file.path(), file) != null) throw new IOException("Duplicate index path: " + file.path());
        }
        // TOML participates in files_digest, but reserved metadata cannot be supplied as payload paths.
        if (root.containsKey("toml")) {
            var tomlFile = parseFile(root.get("toml"), true, effectiveLimits);
            checkedAddSize(totalBytes, tomlFile.fileSize(), effectiveLimits, tomlFile.path());
            files.put(ChickPkgToml.FILE_NAME, tomlFile);
        }
        PathSafety.checkCaseCollisions(files.keySet());

        var charts = new ArrayList<ChartEntry>();
        var seen = new HashSet<String>();
        for (Object item : list(root.getOrDefault("charts", List.of()), "charts")) {
            if (!(item instanceof Map<?, ?> chart) || !(chart.get("path") instanceof String path)
                    || !PathSafety.isChartPath(path) || !seen.add(path))
                throw new IOException("Invalid or duplicate chart path");
            ChickPkgManifest.FileEntry file = files.get(path);
            String sha = hex(chart.get("sha256"), SHA256);
            if (file == null || file.category() != ChickPkgManifest.Category.CHART || !file.sha256().equals(sha))
                throw new IOException("Chart disagrees with indexed file: " + path);
            var org = new ArrayList<String>();
            if (chart.containsKey("org_md5")) {
                for (Object value : list(chart.get("org_md5"), "org_md5")) org.add(hex(value, MD5));
            }
            charts.add(new ChartEntry(path, hex(chart.get("md5"), MD5), sha, org));
        }

        PackageSigner.SignedEnvelope signature = null;
        if (root.containsKey("signature")) {
            Object rawSig = root.get("signature");
            if (!(rawSig instanceof Map<?, ?> sigMap)) {
                throw new IOException("Invalid embedded signature in " + FILE_NAME);
            }
            @SuppressWarnings("unchecked")
            Map<String, Object> typedSig = (Map<String, Object>) sigMap;
            signature = PackageSigner.parseEnvelope(typedSig);
        }
        return new ChickPkgIndex(SCHEMA_VERSION, id, version, charts, List.copyOf(files.values()), signature);
    }

    private static long checkedAddSize(long current, long add, ChickPkgManifest.Limits limits, String path)
            throws IOException {
        try {
            long sum = Math.addExact(current, add);
            if (sum > limits.maxTotalExtractBytes())
                throw new IOException("Indexed file exceeds extraction limits: " + path);
            return sum;
        } catch (ArithmeticException overflow) {
            throw new IOException("Indexed file exceeds extraction limits: " + path, overflow);
        }
    }

    private static List<?> list(Object value, String field) throws IOException {
        if (value instanceof List<?> items) return items;
        throw new IOException("Invalid index list: " + field);
    }

    private static String hex(Object value, Pattern format) throws IOException {
        if (value instanceof String s && format.matcher(s).matches()) return s.toLowerCase(Locale.ROOT);
        throw new IOException("Invalid index hash");
    }

    private static ChickPkgManifest.FileEntry parseFile(Object raw, boolean toml, ChickPkgManifest.Limits limits)
            throws IOException {
        if (!(raw instanceof Map<?, ?> file) || !(file.get("path") instanceof String path)
                || !(file.get("fileSize") instanceof Long size) || size < 0
                || !(file.get("preserve") instanceof Boolean preserve)
                || !(file.get("category") instanceof String category))
            throw new IOException("Invalid package index file");
        if (!path.equals(PathSafety.normalizeRelativePath(path))
                || (toml ? !ChickPkgToml.FILE_NAME.equals(path) : PathSafety.isReservedMetadataPath(path)))
            throw new IOException("Reserved or non-normalized index path: " + path);
        if (size > limits.maxSingleFileBytes())
            throw new IOException("Indexed file exceeds extraction limits: " + path);
        var kind = ChickPkgManifest.Category.parse(category);
        if (!kind.wireValue().equalsIgnoreCase(category) || toml && kind == ChickPkgManifest.Category.CHART)
            throw new IOException("Invalid category for " + path);
        return new ChickPkgManifest.FileEntry(path, size, hex(file.get("sha256"), SHA256), kind, preserve);
    }

    public static ChickPkgIndex fromScan(BgaClassifier.ScanResult scan, Path packageDir) throws IOException {
        var meta = scan.metadata();
        var originalHashes = new ArrayList<String>();
        for (String hash : meta.sabunTargetOrgMd5) originalHashes.add(hex(hash, MD5));
        var files = new ArrayList<ChickPkgManifest.FileEntry>();
        var charts = new ArrayList<ChartEntry>();
        ChickPkgManifest.FileEntry toml = null;
        for (var f : scan.files().values()) {
            var entry = new ChickPkgManifest.FileEntry(f.path(), f.fileSize(), f.sha256(), f.category(), f.preserve());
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
        return new ChickPkgIndex(SCHEMA_VERSION, meta.id, meta.version, charts, files, null);
    }

    public Map<String, ChickPkgManifest.FileEntry> toManifestFiles() {
        var result = new LinkedHashMap<String, ChickPkgManifest.FileEntry>();
        for (var f : files) {
            result.put(f.path(), f);
        }
        return result;
    }

    public ChickPkgManifest toManifest(ChickPkgToml meta) {
        var warnings = new ArrayList<String>();
        for (var f : files) {
            if (!PathSafety.isCp932Encodable(f.path())) warnings.add(f.path());
        }
        var manifestCharts = charts.stream()
                .map(c -> new ChickPkgManifest.ChartEntry(c.path(), c.md5(), c.sha256(), c.orgMd5(), null))
                .toList();
        return new ChickPkgManifest(SCHEMA_VERSION, id, meta == null ? id : meta.name, version,
                "", manifestCharts, toManifestFiles(), warnings);
    }

    public Map<String, Object> toMap() {
        var root = new LinkedHashMap<String, Object>();
        root.put("schemaVersion", schemaVersion);
        root.put("id", id);
        root.put("version", version);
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
        for (var f : files.stream().sorted(Comparator.comparing(ChickPkgManifest.FileEntry::path, String::compareTo)).toList()) {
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
