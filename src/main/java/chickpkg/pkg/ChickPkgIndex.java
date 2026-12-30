package chickpkg.pkg;

import chickpkg.ipfs.PathSafety;
import chickpkg.json.JsonCodec;

import java.io.IOException;
import java.nio.file.Path;
import java.util.*;
import java.util.regex.Pattern;

/** Derived chart lookup and the file descriptors used to reconstruct the signed digest. */
public final class ChickPkgIndex {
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

    private final int schemaVersion;
    private final String id;
    private final String version;
    private final List<ChartEntry> charts;
    private final List<FileEntry> files;
    private final Map<String, List<ChartEntry>> bySha256;
    private final Map<String, List<ChartEntry>> byMd5;
    private final Map<String, List<ChartEntry>> byOrgMd5;

    public ChickPkgIndex(int schemaVersion, String id, String version,
            List<ChartEntry> charts, List<FileEntry> files) {
        this.schemaVersion = schemaVersion;
        this.id = id;
        this.version = version;
        this.charts = List.copyOf(charts);
        this.files = List.copyOf(files);
        var shaMap = new HashMap<String, List<ChartEntry>>();
        var md5Map = new HashMap<String, List<ChartEntry>>();
        var orgMap = new HashMap<String, List<ChartEntry>>();
        for (var chart : this.charts) {
            if (chart.sha256() != null && !chart.sha256().isBlank()) {
                shaMap.computeIfAbsent(chart.sha256().toLowerCase(Locale.ROOT), k -> new ArrayList<>()).add(chart);
            }
            if (chart.md5() != null && !chart.md5().isBlank()) {
                md5Map.computeIfAbsent(chart.md5().toLowerCase(Locale.ROOT), k -> new ArrayList<>()).add(chart);
            }
            if (!chart.orgMd5().isEmpty()) {
                var seenOrg = new HashSet<String>();
                for (String org : chart.orgMd5()) {
                    if (org == null || org.isBlank()) continue;
                    String key = org.toLowerCase(Locale.ROOT);
                    if (seenOrg.add(key)) {
                        orgMap.computeIfAbsent(key, k -> new ArrayList<>()).add(chart);
                    }
                }
            }
        }
        this.bySha256 = freezeIndexMap(shaMap);
        this.byMd5 = freezeIndexMap(md5Map);
        this.byOrgMd5 = freezeIndexMap(orgMap);
    }

    private static Map<String, List<ChartEntry>> freezeIndexMap(Map<String, List<ChartEntry>> source) {
        if (source.isEmpty()) return Map.of();
        var frozen = new HashMap<String, List<ChartEntry>>(source.size());
        for (var entry : source.entrySet()) {
            frozen.put(entry.getKey(), List.copyOf(entry.getValue()));
        }
        return Map.copyOf(frozen);
    }

    public int schemaVersion() {
        return schemaVersion;
    }

    public String id() {
        return id;
    }

    public String version() {
        return version;
    }

    public List<ChartEntry> charts() {
        return charts;
    }

    public List<FileEntry> files() {
        return files;
    }

    public List<ChartEntry> chartsBySha256(String sha256) {
        if (sha256 == null || sha256.isBlank()) return List.of();
        return bySha256.getOrDefault(sha256.toLowerCase(Locale.ROOT), List.of());
    }

    public List<ChartEntry> chartsByMd5(String md5) {
        if (md5 == null || md5.isBlank()) return List.of();
        return byMd5.getOrDefault(md5.toLowerCase(Locale.ROOT), List.of());
    }

    public List<ChartEntry> chartsByOrgMd5(String orgMd5) {
        if (orgMd5 == null || orgMd5.isBlank()) return List.of();
        return byOrgMd5.getOrDefault(orgMd5.toLowerCase(Locale.ROOT), List.of());
    }

    @Override
    public boolean equals(Object o) {
        if (this == o) return true;
        if (!(o instanceof ChickPkgIndex that)) return false;
        return schemaVersion == that.schemaVersion
                && Objects.equals(id, that.id)
                && Objects.equals(version, that.version)
                && Objects.equals(charts, that.charts)
                && Objects.equals(files, that.files);
    }

    @Override
    public int hashCode() {
        return Objects.hash(schemaVersion, id, version, charts, files);
    }

    @Override
    public String toString() {
        return "ChickPkgIndex[schemaVersion=" + schemaVersion + ", id=" + id + ", version=" + version
                + ", charts=" + charts + ", files=" + files + "]";
    }

    public static ChickPkgIndex parse(String jsonText) throws IOException {
        var parsed = JsonCodec.parseObjectWithExactIntField(jsonText, "schemaVersion");
        if (!Long.valueOf(SCHEMA_VERSION).equals(parsed.exactIntValue()))
            throw new IOException("Unsupported package index schema");
        return fromMap(parsed.object());
    }

    public static ChickPkgIndex fromMap(Map<String, Object> root) throws IOException {
        if (root == null) throw new IOException("Invalid package index");
        // JsonCodec.parseObject maps exact JSON integers to Long and floats/exponents/overflows to Double.
        Object rawSchema = root.get("schemaVersion");
        if (!(rawSchema instanceof Long || rawSchema instanceof Integer)
                || ((Number) rawSchema).longValue() != SCHEMA_VERSION)
            throw new IOException("Unsupported package index schema");
        String id = JsonCodec.asString(root, "id");
        String version = JsonCodec.asString(root, "version");
        if (id == null || id.isBlank() || version == null || !version.isEmpty() && !VERSION.matcher(version).matches())
            throw new IOException("Invalid package index id or version");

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
        return new ChickPkgIndex(SCHEMA_VERSION, id, version, charts, List.copyOf(files.values()));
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
        return new ChickPkgIndex(SCHEMA_VERSION, meta.id, meta.version, charts, files);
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
        return root;
    }

    public String toJson() {
        return JsonCodec.stringifyPretty(toMap());
    }
}
