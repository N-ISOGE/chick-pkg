package chickpkg.pkg;

import chickpkg.crypto.PackageSigner;
import chickpkg.ipfs.KuboClient;
import chickpkg.ipfs.PathSafety;
import chickpkg.json.JsonCodec;

import java.io.IOException;
import java.nio.file.Path;
import java.util.*;
import java.util.regex.Pattern;

/** Derived chart lookup, file descriptors for signed digest reconstruction, and optional subpackage lock overlays. */
public record ChickPkgIndex(int schemaVersion, String id, String version,
        List<ChartEntry> charts, List<FileEntry> files, List<SubpackageOverlay> subpackages) {
    public static final String FILE_NAME = "chick-pkg-index.json";
    public static final int SCHEMA_VERSION = 1;
    private static final Pattern SUBPACKAGE_ID = Pattern.compile("[a-z0-9][a-z0-9-]{0,63}");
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

    /** Optional lock overlay in {@code chick-pkg-index.json} pinning a declared subpackage snapshot without altering TOML. */
    public record SubpackageOverlay(String id, String pinCid, String filesDigest) {
        public SubpackageOverlay {
            id = id == null ? "" : id;
            pinCid = pinCid == null ? "" : pinCid;
            filesDigest = filesDigest == null ? "" : filesDigest;
        }

        public boolean hasPinCid() {
            return !pinCid.isEmpty();
        }

        public boolean hasFilesDigest() {
            return !filesDigest.isEmpty();
        }
    }

    public enum SubpackageResolutionMode {
        PINNED_TOML("pinned_toml"),
        DYNAMIC_PINNED_OVERLAY("dynamic_pinned_overlay"),
        DYNAMIC_LIVE_IPNS("dynamic_live_ipns"),
        UNRESOLVED("unresolved");

        private final String wire;

        SubpackageResolutionMode(String wire) {
            this.wire = wire;
        }

        public String wireValue() {
            return wire;
        }
    }

    public record ResolvedSubpackage(
            String id,
            String path,
            SubpackageResolutionMode mode,
            String targetCid,
            String targetIpns,
            String trustedPublicKey,
            String expectedFilesDigest,
            boolean reproducible,
            String warning
    ) {
        public Map<String, Object> toMap() {
            var map = new LinkedHashMap<String, Object>();
            map.put("id", id);
            map.put("path", path);
            map.put("mode", mode.wireValue());
            if (!targetCid.isEmpty()) map.put("pin_cid", targetCid);
            if (!targetIpns.isEmpty()) map.put("ipns", targetIpns);
            if (!trustedPublicKey.isEmpty()) map.put("public_key", trustedPublicKey);
            if (!expectedFilesDigest.isEmpty()) map.put("files_digest", expectedFilesDigest);
            map.put("reproducible", reproducible);
            if (!warning.isEmpty()) map.put("warning", warning);
            return map;
        }
    }

    public ChickPkgIndex {
        charts = List.copyOf(charts);
        files = List.copyOf(files);
        subpackages = List.copyOf(subpackages);
    }

    public ChickPkgIndex(int schemaVersion, String id, String version,
            List<ChartEntry> charts, List<FileEntry> files) {
        this(schemaVersion, id, version, charts, files, List.of());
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
        var subpackages = new ArrayList<SubpackageOverlay>();
        var seenSubIds = new HashSet<String>();
        if (root.containsKey("subpackages")) {
            for (Object item : list(root.get("subpackages"), "subpackages")) {
                var overlay = parseSubpackageOverlay(item);
                if (!seenSubIds.add(overlay.id())) {
                    throw new IOException("Duplicate index subpackage id: " + overlay.id());
                }
                subpackages.add(overlay);
            }
        }
        return new ChickPkgIndex(SCHEMA_VERSION, id, version, charts, List.copyOf(files.values()), subpackages);
    }

    private static SubpackageOverlay parseSubpackageOverlay(Object raw) throws IOException {
        if (!(raw instanceof Map<?, ?> sub) || !(sub.get("id") instanceof String rawId)) {
            throw new IOException("Invalid index subpackage overlay");
        }
        String subId = rawId.trim();
        if (!SUBPACKAGE_ID.matcher(subId).matches()) {
            throw new IOException("Invalid index subpackage id: " + subId);
        }
        String pinCid = "";
        if (sub.containsKey("pin_cid")) {
            if (!(sub.get("pin_cid") instanceof String rawPin)) {
                throw new IOException("Invalid index subpackage pin_cid: " + subId);
            }
            pinCid = rawPin.trim();
            if (!pinCid.isEmpty() && !KuboClient.isValidCid(pinCid)) {
                throw new IOException("Invalid index subpackage pin_cid: " + subId);
            }
        }
        String filesDigest = "";
        if (sub.containsKey("files_digest")) {
            if (!(sub.get("files_digest") instanceof String rawDigest)) {
                throw new IOException("Invalid index hash");
            }
            String trimmed = rawDigest.trim();
            if (!trimmed.isEmpty()) {
                filesDigest = hex(trimmed, SHA256);
            }
        }
        return new SubpackageOverlay(subId, pinCid, filesDigest);
    }

    /**
     * Resolves declared {@code [[subpackages]]} entries against optional {@code chick-pkg-index.json}
     * {@code subpackages[]} lock overlays without altering {@code chick-pkg.toml} XOR semantics.
     */
    public static List<ResolvedSubpackage> resolveSubpackages(
            String parentId,
            List<PackageSigner.SubpackageEntry> declared,
            List<SubpackageOverlay> overlays
    ) throws IOException {
        var declaredById = new LinkedHashMap<String, PackageSigner.SubpackageEntry>();
        for (var ref : declared) {
            if (parentId != null && !parentId.isBlank() && parentId.equals(ref.id())) {
                throw new IOException("Circular subpackage reference detected: " + ref.id());
            }
            declaredById.put(ref.id(), ref);
        }
        var overlayById = new LinkedHashMap<String, SubpackageOverlay>();
        for (var overlay : overlays) {
            var ref = declaredById.get(overlay.id());
            if (ref == null) {
                throw new IOException("Undeclared subpackage overlay: " + overlay.id());
            }
            if (!ref.isPinned() && !ref.isDynamic()) {
                throw new IOException("Cannot overlay unresolved subpackage: " + ref.id());
            }
            if (ref.isPinned() && overlay.hasPinCid() && !ref.cid().equals(overlay.pinCid())) {
                throw new IOException("Subpackage overlay pin_cid conflicts with fixed cid: " + ref.id());
            }
            if (overlayById.put(overlay.id(), overlay) != null) {
                throw new IOException("Duplicate index subpackage id: " + overlay.id());
            }
        }
        var resolved = new ArrayList<ResolvedSubpackage>(declared.size());
        var sortedDeclared = new ArrayList<>(declared);
        sortedDeclared.sort(Comparator.comparing(PackageSigner.SubpackageEntry::id));
        for (var ref : sortedDeclared) {
            var overlay = overlayById.get(ref.id());
            String expectedDigest = overlay == null ? "" : overlay.filesDigest();
            if (ref.isPinned()) {
                resolved.add(new ResolvedSubpackage(ref.id(), ref.path(), SubpackageResolutionMode.PINNED_TOML,
                        ref.cid(), "", "", expectedDigest, true, ""));
            } else if (ref.isDynamic()) {
                if (overlay != null && overlay.hasPinCid()) {
                    resolved.add(new ResolvedSubpackage(ref.id(), ref.path(),
                            SubpackageResolutionMode.DYNAMIC_PINNED_OVERLAY,
                            overlay.pinCid(), ref.ipns(), ref.publicKey(), expectedDigest, true, ""));
                } else {
                    resolved.add(new ResolvedSubpackage(ref.id(), ref.path(),
                            SubpackageResolutionMode.DYNAMIC_LIVE_IPNS,
                            "", ref.ipns(), ref.publicKey(), expectedDigest, false,
                            "Dynamic subpackage '" + ref.id()
                                    + "' has no pin_cid overlay; full offline reproducibility cannot be guaranteed"));
                }
            } else {
                resolved.add(new ResolvedSubpackage(ref.id(), ref.path(), SubpackageResolutionMode.UNRESOLVED,
                        "", "", "", "", false, "Unresolved subpackage '" + ref.id() + "'"));
            }
        }
        return List.copyOf(resolved);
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
        return fromScan(scan, packageDir, List.of());
    }

    public static ChickPkgIndex fromScan(BgaClassifier.ScanResult scan, Path packageDir,
            List<SubpackageOverlay> subpackages) throws IOException {
        var meta = scan.metadata();
        var overlays = subpackages == null ? List.<SubpackageOverlay>of() : List.copyOf(subpackages);
        if (!overlays.isEmpty()) {
            var validated = new ArrayList<SubpackageOverlay>(overlays.size());
            var seen = new HashSet<String>();
            for (var o : overlays) {
                if (!SUBPACKAGE_ID.matcher(o.id()).matches()) {
                    throw new IOException("Invalid index subpackage id: " + o.id());
                }
                if (o.hasPinCid() && !KuboClient.isValidCid(o.pinCid())) {
                    throw new IOException("Invalid index subpackage pin_cid: " + o.id());
                }
                String digest = o.hasFilesDigest() ? hex(o.filesDigest(), SHA256) : "";
                if (!seen.add(o.id())) {
                    throw new IOException("Duplicate index subpackage id: " + o.id());
                }
                validated.add(new SubpackageOverlay(o.id(), o.pinCid(), digest));
            }
            resolveSubpackages(meta.id, meta.subpackages, validated);
            overlays = validated;
        }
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
        return new ChickPkgIndex(SCHEMA_VERSION, meta.id, meta.version, charts, files, overlays);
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
        if (!subpackages.isEmpty()) {
            var subList = new ArrayList<Map<String, Object>>();
            for (var s : subpackages.stream().sorted(Comparator.comparing(SubpackageOverlay::id, String::compareTo)).toList()) {
                var item = new LinkedHashMap<String, Object>();
                item.put("id", s.id());
                if (s.hasPinCid()) item.put("pin_cid", s.pinCid());
                if (s.hasFilesDigest()) item.put("files_digest", s.filesDigest());
                subList.add(item);
            }
            root.put("subpackages", subList);
        }
        return root;
    }

    public String toJson() {
        return JsonCodec.stringifyPretty(toMap());
    }
}
