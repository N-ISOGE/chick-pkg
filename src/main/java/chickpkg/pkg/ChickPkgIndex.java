package chickpkg.pkg;

import chickpkg.crypto.PackageSigner;
import chickpkg.crypto.PackageSigner.SabunBinding;
import chickpkg.crypto.PackageSigner.SubpackageEntry;
import chickpkg.crypto.PackageSigner.SignedEnvelope;
import chickpkg.ipfs.PathSafety;
import chickpkg.json.JsonCodec;

import java.io.IOException;
import java.nio.file.Path;
import java.util.*;
import java.util.regex.Pattern;

/** Derived chart lookup and the file descriptors used to reconstruct the signed digest. */
public record ChickPkgIndex(int schemaVersion, String id, String version, String packageKind,
        List<ChartEntry> charts, List<FileEntry> files, SabunBinding sabun,
        List<SubpackageEntry> subpackages, SignedEnvelope signature) {
    public static final String FILE_NAME = "chick-pkg-index.json";
    public static final int SCHEMA_VERSION = 1;
    private static final Pattern MD5 = Pattern.compile("[0-9a-f]{32}");
    private static final Pattern SHA256 = Pattern.compile("[0-9a-f]{64}");

    public record ChartEntry(String path, String md5, String sha256, List<String> orgMd5,
            List<String> orgSha256) implements PackageSigner.ChartDigestEntry {
        public ChartEntry {
            orgMd5 = List.copyOf(orgMd5);
            orgSha256 = List.copyOf(orgSha256);
        }
    }

    public record FileEntry(String path, long fileSize, String sha256, ChickPkgManifest.Category category,
            boolean preserve) {}

    public ChickPkgIndex {
        charts = charts.stream().sorted(Comparator.comparing(ChartEntry::path)).toList();
        files = files.stream().sorted(Comparator.comparing(FileEntry::path)).toList();
        subpackages = subpackages.stream().sorted(Comparator.comparing(SubpackageEntry::id)).toList();
    }

    public ChickPkgIndex withSignature(SignedEnvelope envelope) {
        return new ChickPkgIndex(schemaVersion, id, version, packageKind, charts, files, sabun, subpackages, envelope);
    }

    public String chartsDigest() {
        return PackageSigner.computeChartsDigest(charts);
    }

    public String filesDigest() {
        return LocalPackageSigner.computeFilesDigest(toManifestFiles());
    }

    public PackageSigner.VerificationResult verify(String trusted, String delegated) throws IOException {
        if (signature == null) throw new IOException("Missing embedded signature");
        return PackageSigner.verifyEnvelope(signature, id, version, packageKind, null, filesDigest(), chartsDigest(),
                sabun, subpackages, trusted, delegated);
    }

    public static ChickPkgIndex parse(String jsonText) throws IOException {
        if (jsonText == null || jsonText.startsWith("\ufeff")) throw new IOException("Invalid package index");
        return fromMap(JsonCodec.parseObjectWithExactIntField(jsonText, "schemaVersion").object());
    }

    static ChickPkgIndex fromMap(Map<String, Object> root) throws IOException {
        if (root == null || !Long.valueOf(SCHEMA_VERSION).equals(root.get("schemaVersion")))
            throw new IOException("Unsupported package index schema");
        ChickPkgToml.keys(root, "", "schemaVersion", "id", "version", "package_kind", "files", "charts",
                "toml", "sabun", "subpackages", "signature");
        String id = JsonCodec.asString(root, "id");
        String version = JsonCodec.asString(root, "version");
        if (id == null || !ChickPkgToml.ID_PATTERN.matcher(id).matches() || version == null)
            throw new IOException("Invalid package index id or version");
        ChickPkgToml.validateVersion(version);
        String kind = JsonCodec.asString(root, "package_kind");
        ChickPkgToml.validateKind(kind);
        var sabun = ChickPkgToml.parseSabun(root, true);
        var subs = ChickPkgToml.parseSubpackages(root, true);

        var files = new LinkedHashMap<String, FileEntry>();
        for (Object raw : list(root.get("files"), "files")) {
            var file = parseFile(raw, "files[" + files.size() + "]");
            if (files.put(file.path(), file) != null) throw new IOException("Duplicate index path: " + file.path());
        }
        // TOML participates in files_digest, but reserved metadata cannot be supplied as payload paths.
        files.put(ChickPkgToml.FILE_NAME, parseFile(root.get("toml"), "toml"));
        long total = 0;
        for (var f : files.values()) {
            if (f.fileSize() > Long.MAX_VALUE - total) throw new IOException("Package size overflow");
            total += f.fileSize();
        }
        PathSafety.checkCaseCollisions(files.keySet());

        var charts = new ArrayList<ChartEntry>();
        var seen = new HashSet<String>();
        for (Object item : list(root.get("charts"), "charts")) {
            if (!(item instanceof Map<?, ?> chart) || !(chart.get("path") instanceof String path)
                    || !PathSafety.isChartPath(path) || !seen.add(path))
                throw new IOException("Invalid or duplicate chart path");
            ChickPkgToml.keys(chart, "charts[" + charts.size() + "].", "path", "sha256", "md5", "org_md5", "org_sha256");
            FileEntry file = files.get(path);
            String sha = hex(chart.get("sha256"), SHA256);
            if (file == null || file.category() != ChickPkgManifest.Category.CHART || !file.sha256().equals(sha))
                throw new IOException("Chart disagrees with indexed file: " + path);
            charts.add(new ChartEntry(path, hex(chart.get("md5"), MD5), sha,
                    hashes(chart, "org_md5", MD5), hashes(chart, "org_sha256", SHA256)));
        }
        for (var f : files.values()) {
            if (f.category() == ChickPkgManifest.Category.CHART && !seen.contains(f.path()))
                throw new IOException("Chart disagrees with indexed file: " + f.path());
        }
        var signature = root.containsKey("signature") ? PackageSigner.parseEnvelopeMap(
                ChickPkgToml.table(root, "signature"), id, version, kind, sabun, subs) : null;
        return new ChickPkgIndex(SCHEMA_VERSION, id, version, kind, charts, List.copyOf(files.values()),
                sabun, subs, signature);
    }

    private static List<String> hashes(Map<?, ?> chart, String key, Pattern format) throws IOException {
        if (!chart.containsKey(key)) return List.of();
        var result = new ArrayList<String>();
        for (var value : list(chart.get(key), key)) {
            String hash = hex(value, format);
            if (!result.isEmpty() && result.get(result.size() - 1).compareTo(hash) >= 0)
                throw new IOException("Unsorted or duplicate " + key);
            result.add(hash);
        }
        if (result.isEmpty()) throw new IOException("Empty " + key);
        return result;
    }

    private static List<?> list(Object value, String field) throws IOException {
        if (value instanceof List<?> items) return items;
        throw new IOException("Invalid index list: " + field);
    }

    private static String hex(Object value, Pattern format) throws IOException {
        if (value instanceof String s && format.matcher(s).matches()) return s.toLowerCase(Locale.ROOT);
        throw new IOException("Invalid index hash");
    }

    private static FileEntry parseFile(Object raw, String field) throws IOException {
        boolean toml = field.equals("toml");
        if (!(raw instanceof Map<?, ?> file) || !(file.get("path") instanceof String path)
                || !(file.get("fileSize") instanceof Long size) || size < 0
                || !(file.get("preserve") instanceof Boolean preserve)
                || !(file.get("category") instanceof String category))
            throw new IOException("Invalid package index file");
        ChickPkgToml.keys(file, field + ".", "path", "fileSize", "sha256", "category", "preserve");
        if (!path.equals(PathSafety.normalizeRelativePath(path))
                || (toml ? !ChickPkgToml.FILE_NAME.equals(path) : PathSafety.isReservedMetadataPath(path)))
            throw new IOException("Reserved or non-normalized index path: " + path);
        var kind = ChickPkgManifest.Category.parse(category);
        if (!kind.wireValue().equals(category) || toml && (kind != ChickPkgManifest.Category.OTHER || preserve))
            throw new IOException("Invalid category for " + path);
        return new FileEntry(path, size, hex(file.get("sha256"), SHA256), kind, preserve);
    }

    public static ChickPkgIndex fromScan(BgaClassifier.ScanResult scan, Path packageDir) throws IOException {
        var meta = scan.metadata();
        var md5s = List.copyOf(new TreeSet<>(meta.sabunTargetOrgMd5));
        var shas = List.copyOf(new TreeSet<>(meta.sabunTargetOrgSha256));
        var files = new ArrayList<FileEntry>();
        var charts = new ArrayList<ChartEntry>();
        FileEntry toml = null;
        for (var f : scan.files().values()) {
            var entry = new FileEntry(f.path(), f.fileSize(), f.sha256(), f.category(), f.preserve());
            if (ChickPkgToml.FILE_NAME.equals(f.path())) toml = entry;
            else files.add(entry);
            if (f.category() == ChickPkgManifest.Category.CHART) {
                if (!PathSafety.isChartPath(f.path())) throw new IOException("Invalid chart path: " + f.path());
                String md5 = !f.md5().isEmpty() ? f.md5() : scan.chartMd5s().getOrDefault(f.path(), "");
                if (md5.isEmpty()) throw new IOException("Missing chart MD5: " + f.path());
                charts.add(new ChartEntry(f.path(), md5, f.sha256(), md5s, shas));
            }
        }
        if (toml == null) throw new IOException("Missing chick-pkg.toml");
        files.add(toml);
        return new ChickPkgIndex(SCHEMA_VERSION, meta.id, meta.version, meta.packageKind, charts, files,
                meta.sabunBinding, meta.subpackages, null);
    }

    public Map<String, ChickPkgManifest.FileEntry> toManifestFiles() {
        var result = new LinkedHashMap<String, ChickPkgManifest.FileEntry>();
        var md5s = new HashMap<String, String>();
        for (var chart : charts) md5s.put(chart.path(), chart.md5());
        for (var f : files) {
            result.put(f.path(), new ChickPkgManifest.FileEntry(
                    f.path(), f.fileSize(), f.sha256(), f.category(), f.preserve(), md5s.getOrDefault(f.path(), "")));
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
        if (!subpackages.isEmpty()) root.put("subpackages", subpackages.stream().map(SubpackageEntry::toMap).toList());
        var chartList = new ArrayList<Map<String, Object>>();
        for (var c : charts) {
            var item = new LinkedHashMap<String, Object>();
            item.put("path", c.path());
            item.put("md5", c.md5());
            item.put("sha256", c.sha256());
            if (!c.orgMd5().isEmpty()) item.put("org_md5", c.orgMd5());
            if (!c.orgSha256().isEmpty()) item.put("org_sha256", c.orgSha256());
            chartList.add(item);
        }
        root.put("charts", chartList);
        var payload = new ArrayList<Map<String, Object>>();
        for (var f : files) {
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
