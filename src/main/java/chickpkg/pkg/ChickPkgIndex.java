package chickpkg.pkg;

import chickpkg.crypto.PackageSigner;
import chickpkg.ipfs.PathSafety;
import chickpkg.json.JsonCodec;

import java.io.IOException;
import java.nio.file.Path;
import java.util.*;
import java.util.regex.Pattern;

/** Derived chart lookup, file descriptors, and optional embedded signature ({@code chick-pkg-sig-v4}). */
public record ChickPkgIndex(int schemaVersion, String id, String version,
        List<ChartEntry> charts, List<FileEntry> files, PackageSigner.SignedEnvelope signature) {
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
        charts = List.copyOf(charts);
        files = List.copyOf(files);
    }

    public ChickPkgIndex(int schemaVersion, String id, String version,
            List<ChartEntry> charts, List<FileEntry> files) {
        this(schemaVersion, id, version, charts, files, null);
    }

    public ChickPkgIndex withSignature(PackageSigner.SignedEnvelope sig) {
        return new ChickPkgIndex(schemaVersion, id, version, charts, files, sig);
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
        PackageSigner.SignedEnvelope signature = null;
        if (root.containsKey("signature")) {
            Map<String, Object> sigMap = JsonCodec.asObject(root, "signature");
            if (sigMap == null) throw new IOException("Invalid package index signature");
            signature = PackageSigner.parseEnvelope(sigMap);
        }
        return new ChickPkgIndex(SCHEMA_VERSION, id, version, charts, List.copyOf(files.values()), signature);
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
        if (signature != null) root.put("signature", signature.toMap());
        return root;
    }

    public String toJson() {
        return JsonCodec.stringifyPretty(toMap());
    }
}
