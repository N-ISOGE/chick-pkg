package chickpkg.pkg;

import chickpkg.crypto.PackageSigner;
import chickpkg.ipfs.KuboClient;
import chickpkg.ipfs.PathSafety;
import chickpkg.json.JsonCodec;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.ByteBuffer;
import java.nio.charset.CharacterCodingException;
import java.nio.charset.Charset;
import java.nio.charset.CodingErrorAction;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.*;

/**
 * 3-layer BGA classifier & arbitrary folder-tree scanner:
 * - Package boundary: ./chick-pkg.toml forms the upper boundary; chart files (.bms/.bme/.bml/.pms/.bmson)
 *   form leaf song boundaries at any nesting depth (including non-standalone leaf chart folders).
 * - Nested chick-pkg.toml: separated into independent subpackages by default (or absorbed when absorb_nested = true).
 * - Default ignore (packaging time): runtime/OS artifacts (.beatoraja-*, .DS_Store, Thumbs.db, desktop.ini, ._*, dot-dirs)
 *   plus optional [ignore].patterns globs; author-bundled extras (e.g. .bms_, .xxx, readme.txt) are preserved as OTHER.
 * - Level 0 BGA: video extensions ONLY (.mp4, .m4v, .wmv, .webm, .mpg, .mpeg, .m1v, .m2v, .avi), including
 *   dual-format same-stem video groups scoped per leaf song folder. Static #BMPxx images (.bmp/.png/.jpg/etc.) and
 *   #STAGEFILE/#BANNER/#BACKBMP (including all #RANDOM branches) are kept by default unless [bga].include overrides.
 * - Level 1: Optional [bga].include / [bga].exclude and [preserve].paths globs from chick-pkg.toml.
 */
public final class BgaClassifier {
    /** Exact video extensions from beatoraja VideoFormat.java */
    public static final Set<String> VIDEO_EXTENSIONS = Set.of(
            "mp4", "m4v", "wmv", "webm", "mpg", "mpeg", "m1v", "m2v", "avi"
    );
    /** Exact picture extensions from beatoraja ResourceResolver.java (retained by default, not excluded as BGA) */
    public static final Set<String> PICTURE_EXTENSIONS = Set.of(
            "jpg", "jpeg", "gif", "bmp", "png", "tga"
    );
    /** Built-in OS/runtime junk filenames ignored at packaging/index time */
    private static final Set<String> DEFAULT_IGNORED_FILES = Set.of(
            ".ds_store", "thumbs.db", "desktop.ini"
    );

    private static final Charset CP932 = Charset.forName("MS932");
    /** Upper bound for in-memory chart header buffering during local scans (oversized charts fall back to Level 0 video BGA). */
    public static final int MAX_CHART_HEADER_BYTES = 4 * 1024 * 1024;
    private static final int STREAM_BUFFER_BYTES = 64 * 1024;

    public interface ScanResult {
        ChickPkgToml metadata();
        Map<String, ChickPkgManifest.FileEntry> files();
        default Map<String, String> chartMd5s() { return Map.of(); }
    }

    public record ClassifiedPackage(
            ChickPkgToml metadata,
            Map<String, ChickPkgManifest.FileEntry> files,
            List<String> excludedNestedPackages,
            List<String> ignoredPaths,
            List<String> songDirs,
            List<String> cp932Warnings,
            Map<String, String> chartMd5s
    ) implements ScanResult {
        public ClassifiedPackage {
            chartMd5s = chartMd5s == null ? Map.of() : Map.copyOf(chartMd5s);
        }

        public ClassifiedPackage(
                ChickPkgToml metadata,
                Map<String, ChickPkgManifest.FileEntry> files,
                List<String> excludedNestedPackages,
                List<String> ignoredPaths,
                List<String> songDirs,
                List<String> cp932Warnings
        ) {
            this(metadata, files, excludedNestedPackages, ignoredPaths, songDirs, cp932Warnings, Map.of());
        }

        public ClassifiedPackage(
                ChickPkgToml metadata,
                Map<String, ChickPkgManifest.FileEntry> files,
                List<String> excludedNestedPackages,
                List<String> cp932Warnings
        ) {
            this(metadata, files, excludedNestedPackages, List.of(), List.of(), cp932Warnings, Map.of());
        }
    }

    private record StreamedChart(long size, String sha256, String md5, byte[] headerBytes, boolean truncated) {}
    private record HashedFile(long size, String sha256) {}

    private BgaClassifier() {}

    /** Returns true when a relative path matches built-in runtime/OS ignore rules. */
    public static boolean isDefaultIgnoredPath(String normalizedRelPath) {
        if (normalizedRelPath == null || normalizedRelPath.isBlank()) return true;
        String[] parts = normalizedRelPath.replace('\\', '/').split("/");
        for (int i = 0; i < parts.length; i++) {
            String seg = parts[i];
            String lower = seg.toLowerCase(Locale.ROOT);
            boolean isLast = (i == parts.length - 1);
            if (!isLast) {
                if (seg.startsWith(".") || lower.startsWith(".beatoraja-")) return true;
            } else {
                if (DEFAULT_IGNORED_FILES.contains(lower) || lower.startsWith("._") || lower.startsWith(".beatoraja-")) {
                    return true;
                }
            }
        }
        return false;
    }

    /**
     * Scans a local package root containing chick-pkg.toml, applies nested boundaries and default/custom
     * ignore filters, reverse-traces all leaf song directories from chart files, and classifies Level 0 + Level 1 BGA.
     */
    public static ClassifiedPackage scanLocalPackage(Path packageRoot) throws IOException {
        return scanLocalPackage(packageRoot, null);
    }

    public static ClassifiedPackage scanLocalPackage(Path packageRoot, Path dataDir) throws IOException {
        Path root = packageRoot.toAbsolutePath().normalize();
        PathSafety.rejectSymlinkOrReparsePoint(root);
        if (dataDir != null) {
            Path data = dataDir.toAbsolutePath().normalize();
            Path ancestor = data;
            while (ancestor.getParent() != null && Files.notExists(ancestor)) ancestor = ancestor.getParent();
            Path realData = ancestor.toRealPath().resolve(ancestor.relativize(data)).normalize();
            Path realRoot = root.toRealPath();
            if (data.startsWith(root) || root.startsWith(data) || realData.startsWith(realRoot) || realRoot.startsWith(realData))
                throw new IOException("Package and data directories must not overlap");
        }
        Path tomlPath = root.resolve(ChickPkgToml.FILE_NAME);
        if (!Files.isRegularFile(tomlPath, LinkOption.NOFOLLOW_LINKS)) {
            throw new IOException("Missing " + ChickPkgToml.FILE_NAME + " in " + root);
        }
        if (Files.size(tomlPath) > KuboClient.MAX_MANIFEST_BYTES)
            throw new IOException("chick-pkg.toml exceeds size limit");
        String source = Files.readString(tomlPath, StandardCharsets.UTF_8);
        ChickPkgToml meta = ChickPkgToml.parse(source);

        List<String> rawRelPaths = new ArrayList<>();
        List<String> excludedSubPackages = new ArrayList<>();
        List<String> ignoredPaths = new ArrayList<>();
        Set<String> declaredSubPaths = declaredSubpackagePathsLower(meta);
        walkRespectingNestedPackages(root, root, meta.absorbNested, declaredSubPaths,
                rawRelPaths, excludedSubPackages, ignoredPaths);

        var scan = classify(meta, rawRelPaths, excludedSubPackages, ignoredPaths, root, null);
        if (!scan.files().get(ChickPkgToml.FILE_NAME).sha256().equals(ThreeWayDiff.sha256OfText(source)))
            throw new IOException("Metadata changed while scanning");
        return scan;
    }

    @FunctionalInterface
    interface ChartReader {
        byte[] read(String path) throws IOException;
    }

    static ClassifiedPackage classify(ChickPkgToml meta, List<String> allRelPaths,
            List<String> excludedSubPackages, Path root, ChartReader charts) throws IOException {
        return classify(meta, allRelPaths, excludedSubPackages, List.of(), root, charts);
    }

    static ClassifiedPackage classify(ChickPkgToml meta, List<String> allRelPaths,
            List<String> excludedSubPackages, List<String> preIgnored, Path root, ChartReader charts) throws IOException {
        List<GlobMatcher> ignoreMatchers = GlobMatcher.compile("[ignore].patterns", meta.ignorePatterns);
        List<String> ignoredPaths = new ArrayList<>(preIgnored);
        List<String> filteredPaths = new ArrayList<>(allRelPaths.size());
        for (String rel : allRelPaths) {
            if (isDefaultIgnoredPath(rel) || (!rel.equals(ChickPkgToml.FILE_NAME) && matchesAny(rel, ignoreMatchers))) {
                ignoredPaths.add(rel);
            } else {
                filteredPaths.add(rel);
            }
        }
        filteredPaths.sort(String::compareTo);
        ignoredPaths.sort(String::compareTo);
        PathSafety.checkCaseCollisions(filteredPaths);

        // 2. Reverse-trace all leaf song directories from chart files (.bms/.bme/.bml/.pms/.bmson)
        Map<String, List<String>> dirToFiles = new LinkedHashMap<>();
        Set<String> songDirs = new LinkedHashSet<>();
        for (String rel : filteredPaths) {
            String dir = parentRel(rel);
            dirToFiles.computeIfAbsent(dir, k -> new ArrayList<>()).add(rel);
            if (PathSafety.isChartPath(rel)) {
                songDirs.add(dir);
            }
        }

        // 3. Precompute closest owning songDir per file in O(N * depth) instead of O(S * N)
        Map<String, List<String>> songDirToScopedFiles = new LinkedHashMap<>();
        for (String rel : filteredPaths) {
            String owner = findClosestSongDir(parentRel(rel), songDirs);
            if (owner != null) {
                songDirToScopedFiles.computeIfAbsent(owner, k -> new ArrayList<>()).add(rel);
            }
        }

        // 4. Level 0: Song-folder-scoped video-only BGA detection (single-pass bounded streaming for local charts)
        Map<String, StreamedChart> streamedCharts = new HashMap<>();
        ChartReader effectiveCharts = charts != null ? charts : rel -> {
            Path full = PathSafety.resolveContained(root, rel);
            StreamedChart streamed = streamChartFile(full, MAX_CHART_HEADER_BYTES);
            streamedCharts.put(rel, streamed);
            return streamed.truncated() ? null : streamed.headerBytes();
        };
        Set<String> bgaPaths = new HashSet<>();
        for (String songDir : songDirs) {
            List<String> directFiles = dirToFiles.getOrDefault(songDir, List.of());
            List<String> scopedFiles = songDirToScopedFiles.getOrDefault(songDir, List.of());
            classifySongDirBga(effectiveCharts, songDir, directFiles, scopedFiles, meta.preserveStagefile, bgaPaths);
        }

        // 5. Level 1: Author [bga].include / [bga].exclude glob overrides + [preserve].paths
        List<GlobMatcher> incMatchers = GlobMatcher.compile("[bga].include", meta.bgaIncludeGlobs);
        List<GlobMatcher> excMatchers = GlobMatcher.compile("[bga].exclude", meta.bgaExcludeGlobs);
        List<GlobMatcher> presMatchers = GlobMatcher.compile("[preserve].paths", meta.preserveGlobs);

        Map<String, ChickPkgManifest.FileEntry> entries = new LinkedHashMap<>();
        Map<String, String> chartMd5s = new LinkedHashMap<>();
        List<String> cp932Warnings = new ArrayList<>();
        for (String rel : filteredPaths) {
            boolean isBga = bgaPaths.contains(rel);
            if (matchesAny(rel, incMatchers)) isBga = true;
            if (matchesAny(rel, excMatchers)) isBga = false;
            boolean toml = rel.equals(ChickPkgToml.FILE_NAME);
            boolean preserve = !toml && matchesAny(rel, presMatchers);

            ChickPkgManifest.Category cat;
            if (PathSafety.isChartPath(rel)) cat = ChickPkgManifest.Category.CHART;
            else if (!toml && isBga) cat = ChickPkgManifest.Category.BGA;
            else if (isAudioExt(rel)) cat = ChickPkgManifest.Category.AUDIO;
            else cat = ChickPkgManifest.Category.OTHER;

            long size;
            String sha;
            String md5 = "";
            if (root == null) {
                size = -1;
                sha = "";
            } else {
                StreamedChart cachedChart = streamedCharts.get(rel);
                if (cachedChart != null) {
                    size = cachedChart.size();
                    sha = cachedChart.sha256();
                    md5 = cachedChart.md5();
                    chartMd5s.put(rel, md5);
                } else if (cat == ChickPkgManifest.Category.CHART) {
                    Path full = PathSafety.resolveContained(root, rel);
                    StreamedChart streamed = streamChartFile(full, MAX_CHART_HEADER_BYTES);
                    size = streamed.size();
                    sha = streamed.sha256();
                    md5 = streamed.md5();
                    chartMd5s.put(rel, md5);
                } else {
                    Path full = PathSafety.resolveContained(root, rel);
                    HashedFile hashed = streamHashFile(full);
                    size = hashed.size();
                    sha = hashed.sha256();
                }
            }
            entries.put(rel, new ChickPkgManifest.FileEntry(rel, size, sha, cat, preserve, md5));
            if (!PathSafety.isCp932Encodable(rel)) cp932Warnings.add(rel);
        }

        return new ClassifiedPackage(meta, entries, excludedSubPackages, ignoredPaths,
                new ArrayList<>(songDirs), cp932Warnings, chartMd5s);
    }

    static String findClosestSongDir(String fileDir, Set<String> allSongDirs) {
        String cur = fileDir;
        while (true) {
            if (allSongDirs.contains(cur)) return cur;
            if (cur.isEmpty()) return null;
            cur = parentRel(cur);
        }
    }

    enum DirExclusion {
        NONE,
        IGNORED,
        NESTED_PACKAGE
    }

    @FunctionalInterface
    interface IoBooleanSupplier {
        boolean getAsBoolean() throws IOException;
    }

    static Set<String> declaredSubpackagePathsLower(ChickPkgToml meta) {
        if (meta == null || meta.subpackages.isEmpty()) return Set.of();
        Set<String> declared = new HashSet<>(meta.subpackages.size());
        for (PackageSigner.SubpackageEntry ref : meta.subpackages) {
            declared.add(ref.path().toLowerCase(Locale.ROOT));
        }
        return declared;
    }

    /**
     * Evaluates directory exclusions before path normalization and entry counting:
     * dot-directories / {@code .beatoraja-*} directories, declared subpackages (case-insensitive),
     * and undeclared nested package roots when {@code absorbNested} is false.
     */
    static DirExclusion classifyDirectoryExclusion(
            String dirName,
            String rawRelDir,
            boolean absorbNested,
            Set<String> declaredSubPathsLower,
            IoBooleanSupplier hasNestedToml
    ) throws IOException {
        if (dirName.startsWith(".") || dirName.toLowerCase(Locale.ROOT).startsWith(".beatoraja-")) {
            return DirExclusion.IGNORED;
        }
        if (rawRelDir != null && !rawRelDir.isEmpty()) {
            String normalizedRel = rawRelDir.replace('\\', '/').toLowerCase(Locale.ROOT);
            if (declaredSubPathsLower.contains(normalizedRel)) {
                return DirExclusion.NESTED_PACKAGE;
            }
        }
        if (!absorbNested && hasNestedToml != null && hasNestedToml.getAsBoolean()) {
            return DirExclusion.NESTED_PACKAGE;
        }
        return DirExclusion.NONE;
    }

    /**
     * Evaluates file exclusions before path normalization and entry counting:
     * exact lowercase root {@code chick-pkg-index.json},
     * built-in default ignored paths, and absorbed nested {@code chick-pkg.toml} (case-insensitive).
     */
    static boolean isExcludedTraversalFile(String fileName, String rawRelPath, boolean isRoot, boolean absorbNested) {
        String unified = rawRelPath.replace('\\', '/');
        if (isRoot && unified.equals(ChickPkgIndex.FILE_NAME)) {
            return true;
        }
        if (isDefaultIgnoredPath(unified)) {
            return true;
        }
        return absorbNested && !isRoot && fileName.equalsIgnoreCase(ChickPkgToml.FILE_NAME);
    }

    /**
     * Streams a chart file once to compute exact SHA-256, legacy BMS table lookup MD5, byte size,
     * and bounded header bytes (up to {@code maxHeaderBytes}). Oversized charts drop the header buffer
     * immediately and fall back to Level 0 video classification without OOM.
     */
    @SuppressWarnings("java:S4790")
    private static StreamedChart streamChartFile(Path file, int maxHeaderBytes) throws IOException {
        try {
            MessageDigest sha = MessageDigest.getInstance("SHA-256");
            MessageDigest md5 = MessageDigest.getInstance("MD5");
            byte[] buf = new byte[STREAM_BUFFER_BYTES];
            ByteArrayOutputStream headerBuf = new ByteArrayOutputStream();
            boolean truncated = false;
            long totalSize = 0L;
            try (InputStream in = Files.newInputStream(file, LinkOption.NOFOLLOW_LINKS)) {
                int n;
                while ((n = in.read(buf)) > 0) {
                    sha.update(buf, 0, n);
                    md5.update(buf, 0, n);
                    totalSize += n;
                    if (!truncated) {
                        if (totalSize <= maxHeaderBytes) {
                            headerBuf.write(buf, 0, n);
                        } else {
                            truncated = true;
                            headerBuf = null;
                        }
                    }
                }
            }
            HexFormat hex = HexFormat.of();
            return new StreamedChart(totalSize, hex.formatHex(sha.digest()), hex.formatHex(md5.digest()),
                    truncated ? null : headerBuf.toByteArray(), truncated);
        } catch (NoSuchAlgorithmException e) {
            throw new AssertionError(e);
        }
    }

    private static HashedFile streamHashFile(Path file) throws IOException {
        try {
            MessageDigest sha = MessageDigest.getInstance("SHA-256");
            byte[] buf = new byte[STREAM_BUFFER_BYTES];
            long totalSize = 0L;
            try (InputStream in = Files.newInputStream(file, LinkOption.NOFOLLOW_LINKS)) {
                int n;
                while ((n = in.read(buf)) > 0) {
                    sha.update(buf, 0, n);
                    totalSize += n;
                }
            }
            return new HashedFile(totalSize, HexFormat.of().formatHex(sha.digest()));
        } catch (NoSuchAlgorithmException e) {
            throw new AssertionError(e);
        }
    }

    private static List<Path> listSortedChildren(Path dir) throws IOException {
        try (var stream = Files.list(dir)) {
            return stream.sorted(Comparator.comparing(p -> p.getFileName().toString(), String::compareTo)).toList();
        }
    }

    private static boolean containsMetadataFile(List<Path> children) {
        for (Path p : children) {
            if (p.getFileName().toString().equalsIgnoreCase(ChickPkgToml.FILE_NAME)
                    && Files.isRegularFile(p, LinkOption.NOFOLLOW_LINKS)) {
                return true;
            }
        }
        return false;
    }

    private static void walkRespectingNestedPackages(
            Path root,
            Path dir,
            boolean absorbNested,
            Set<String> declaredSubPathsLower,
            List<String> outFiles,
            List<String> excludedNested,
            List<String> outIgnored
    ) throws IOException {
        PathSafety.rejectSymlinkOrReparsePoint(dir);
        List<Path> children = listSortedChildren(dir);
        walkDirectoryChildren(root, dir, children, absorbNested, declaredSubPathsLower,
                outFiles, excludedNested, outIgnored);
    }

    private static void walkDirectoryChildren(
            Path root,
            Path dir,
            List<Path> children,
            boolean absorbNested,
            Set<String> declaredSubPathsLower,
            List<String> outFiles,
            List<String> excludedNested,
            List<String> outIgnored
    ) throws IOException {
        boolean isRoot = dir.equals(root);
        for (Path child : children) {
            PathSafety.rejectSymlinkOrReparsePoint(child);
            String leaf = child.getFileName().toString();
            if (leaf.indexOf('\\') >= 0) throw new IOException("Invalid path separator in filename: " + leaf);
            if (isRoot && PathSafety.isRetiredMetadata(leaf))
                throw new IOException("Retired package metadata: " + leaf);
            if (isRoot && PathSafety.isReservedMetadataPath(leaf)
                    && (!Files.isRegularFile(child, LinkOption.NOFOLLOW_LINKS)
                        || !(leaf.equals(ChickPkgToml.FILE_NAME) || leaf.equals(ChickPkgIndex.FILE_NAME))))
                throw new IOException("Non-canonical reserved metadata path: " + leaf);
            if (Files.isDirectory(child, LinkOption.NOFOLLOW_LINKS)) {
                String dirName = child.getFileName().toString();
                String relDir = root.relativize(child).toString().replace('\\', '/');
                DirExclusion dirExcl = classifyDirectoryExclusion(dirName, relDir, absorbNested,
                        declaredSubPathsLower, null);
                if (dirExcl == DirExclusion.IGNORED) {
                    outIgnored.add(relDir + "/");
                    continue;
                }
                if (dirExcl == DirExclusion.NESTED_PACKAGE) {
                    excludedNested.add(relDir);
                    continue;
                }
                List<Path> grandChildren = listSortedChildren(child);
                if (!absorbNested && containsMetadataFile(grandChildren)) {
                    excludedNested.add(relDir);
                    continue;
                }
                walkDirectoryChildren(root, child, grandChildren, absorbNested, declaredSubPathsLower,
                        outFiles, excludedNested, outIgnored);
            } else if (Files.isRegularFile(child, LinkOption.NOFOLLOW_LINKS)) {
                String fileName = child.getFileName().toString();
                String rawRel = root.relativize(child).toString().replace('\\', '/');
                if (isExcludedTraversalFile(fileName, rawRel, isRoot, absorbNested)) {
                    outIgnored.add(rawRel);
                    continue;
                }
                outFiles.add(PathSafety.normalizeRelativePath(rawRel));
            }
        }
    }

    /**
     * Level 0 video-only BGA classifier:
     * - Only video extensions (VIDEO_EXTENSIONS) are classified as BGA.
     * - Static #BMPxx images (.bmp/.png/.jpg/.gif/.tga) and #STAGEFILE/#BANNER/#BACKBMP
     *   (including declarations inside #RANDOM branches) are retained as non-BGA by default.
     * - Dual-format videos sharing a stem (e.g. BGA.mp4 + BGA.mpg) are grouped together as BGA
     *   even when charts reference only one format or an older extension (.avi/.mpg).
     */
    private static void classifySongDirBga(
            ChartReader charts,
            String songDir,
            List<String> directFiles,
            List<String> scopedFiles,
            boolean preserveStagefile,
            Set<String> outBga
    ) throws IOException {
        Set<String> referencedBgaStemsLower = new HashSet<>();
        Set<String> referencedBgaExactLower = new HashSet<>();
        Set<String> stageKeepLower = new HashSet<>();

        for (String rel : directFiles) {
            if (!PathSafety.isChartPath(rel)) continue;
            byte[] chartFile = charts.read(rel);
            if (chartFile == null) continue;
            if (rel.toLowerCase(Locale.ROOT).endsWith(".bmson")) {
                parseBmsonBgaHeaders(chartFile, referencedBgaExactLower, referencedBgaStemsLower, stageKeepLower);
            } else {
                parseBmsBgaHeaders(chartFile, referencedBgaExactLower, referencedBgaStemsLower, stageKeepLower);
            }
        }

        String prefix = songDir.isEmpty() ? "" : songDir + "/";
        for (String rel : scopedFiles) {
            if (PathSafety.isChartPath(rel)) continue;
            String localRel = songDir.isEmpty() ? rel : rel.substring(prefix.length());
            String lowerRel = localRel.toLowerCase(Locale.ROOT);
            String ext = extensionOf(lowerRel);
            if (!VIDEO_EXTENSIONS.contains(ext)) {
                // Static #BMPxx images and non-video files are kept by default
                continue;
            }
            if (preserveStagefile && stageKeepLower.contains(lowerRel)) {
                continue;
            }
            String stemRelLower = stemOfPath(lowerRel);
            boolean isDirectChild = !localRel.contains("/");
            // 1. Any video file directly inside a song folder (covers dual-format BGA.mp4 + BGA.mpg)
            // 2. Or any video file in a relative subfolder matched by exact ref or same-stem replacement
            if (isDirectChild || referencedBgaExactLower.contains(lowerRel) || referencedBgaStemsLower.contains(stemRelLower)) {
                outBga.add(rel);
            }
        }
    }

    private static void parseBmsBgaHeaders(
            byte[] chartFile,
            Set<String> exactLower,
            Set<String> stemsLower,
            Set<String> stageKeepLower
    ) throws IOException {
        String text = decodeUtf8OrCp932(chartFile);
        if (text.startsWith("\uFEFF")) text = text.substring(1);
        for (var lines = text.lines().iterator(); lines.hasNext();) {
            String line = lines.next().strip();
            if (!line.startsWith("#")) continue;
            int split = 1;
            while (split < line.length() && !Character.isWhitespace(line.charAt(split))) split++;
            if (split == line.length()) continue;
            String header = line.substring(0, split);
            String value = line.substring(split).stripLeading();
            if (header.equalsIgnoreCase("#STAGEFILE") || header.equalsIgnoreCase("#BANNER")
                    || header.equalsIgnoreCase("#BACKBMP")) {
                String ref = normalizeLocalRef(value);
                if (ref != null) stageKeepLower.add(ref.toLowerCase(Locale.ROOT));
            } else if (header.equalsIgnoreCase("#VIDEOFILE") || isBmpHeader(header)) {
                addBgaRef(value, exactLower, stemsLower);
            }
        }
    }

    private static boolean isBmpHeader(String header) {
        return header.length() == 6 && header.regionMatches(true, 0, "#BMP", 0, 4)
                && isAsciiAlphanumeric(header.charAt(4)) && isAsciiAlphanumeric(header.charAt(5));
    }

    private static boolean isAsciiAlphanumeric(char c) {
        return (c >= '0' && c <= '9') || (c >= 'A' && c <= 'Z') || (c >= 'a' && c <= 'z');
    }

    private static void parseBmsonBgaHeaders(
            byte[] chartFile,
            Set<String> exactLower,
            Set<String> stemsLower,
            Set<String> stageKeepLower
    ) {
        try {
            String text = decodeUtf8OrCp932(chartFile);
            if (text.startsWith("\uFEFF")) text = text.substring(1);
            Map<String, Object> root = JsonCodec.parseObject(text);
            Map<String, Object> info = JsonCodec.asObject(root, "info");
            if (info != null) {
                for (String key : List.of("eyecatch_image", "title_image", "banner_image", "back_image")) {
                    String ref = normalizeLocalRef(JsonCodec.asString(info, key));
                    if (ref != null) stageKeepLower.add(ref.toLowerCase(Locale.ROOT));
                }
            }
            Map<String, Object> bga = JsonCodec.asObject(root, "bga");
            if (bga != null) {
                List<Object> headers = JsonCodec.asList(bga, "bga_header");
                if (headers != null) {
                    for (Object h : headers) {
                        if (h instanceof Map<?, ?> m) {
                            Object nameObj = m.get("name");
                            if (nameObj instanceof String s) {
                                addBgaRef(s, exactLower, stemsLower);
                            }
                        }
                    }
                }
            }
        } catch (IOException | IllegalArgumentException ignored) {
            // Best-effort header scan; malformed BMSON still gets video-extension Level 0 classification
        }
    }

    private static void addBgaRef(String rawRef, Set<String> exactLower, Set<String> stemsLower) {
        String norm = normalizeLocalRef(rawRef);
        if (norm == null) return;
        String lower = norm.toLowerCase(Locale.ROOT);
        exactLower.add(lower);
        stemsLower.add(stemOfPath(lower));
    }

    private static String normalizeLocalRef(String raw) {
        if (raw == null) return null;
        String s = raw.trim().replace('\\', '/');
        while (s.startsWith("./")) s = s.substring(2);
        if (s.isEmpty() || s.startsWith("/")) return null;
        String[] parts = s.split("/", -1);
        for (String seg : parts) {
            if (seg.isEmpty() || seg.equals(".") || seg.equals("..")) return null;
        }
        return s;
    }

    static String decodeUtf8OrCp932(byte[] raw) throws IOException {
        try {
            return StandardCharsets.UTF_8.newDecoder()
                    .onMalformedInput(CodingErrorAction.REPORT)
                    .onUnmappableCharacter(CodingErrorAction.REPORT)
                    .decode(ByteBuffer.wrap(raw))
                    .toString();
        } catch (CharacterCodingException e) {
            return new String(raw, CP932);
        }
    }

    private static boolean matchesAny(String relPath, List<GlobMatcher> matchers) {
        for (GlobMatcher matcher : matchers) {
            if (matcher.matches(relPath)) return true;
        }
        return false;
    }

    static String parentRel(String rel) {
        int slash = rel.lastIndexOf('/');
        return slash < 0 ? "" : rel.substring(0, slash);
    }

    private static String extensionOf(String lowerRel) {
        int slash = lowerRel.lastIndexOf('/');
        int dot = lowerRel.lastIndexOf('.');
        return dot > slash ? lowerRel.substring(dot + 1) : "";
    }

    private static String stemOfPath(String lowerRel) {
        int slash = lowerRel.lastIndexOf('/');
        int dot = lowerRel.lastIndexOf('.');
        return dot > slash ? lowerRel.substring(0, dot) : lowerRel;
    }

    private static boolean isAudioExt(String rel) {
        String ext = extensionOf(rel.toLowerCase(Locale.ROOT));
        return ext.equals("wav") || ext.equals("ogg") || ext.equals("flac") || ext.equals("mp3") || ext.equals("opus");
    }
}
