package chickpkg.pkg;

import java.util.*;

/**
 * Validated in-memory package descriptor and resource guardrails derived from the 2-file contract
 * ({@code chick-pkg.toml} + {@code chick-pkg-index.json}).
 */
public final class ChickPkgManifest {
    public static final int SCHEMA_VERSION = 1;
    public static final long DEFAULT_MAX_PACKAGE_DOWNLOAD_BYTES = 8L << 30; // 8 GiB
    public static final long DEFAULT_MAX_TOTAL_EXTRACT_BYTES = 16L << 30;   // 16 GiB
    public static final long DEFAULT_MAX_SINGLE_FILE_BYTES = 4L << 30;      // 4 GiB
    public static final int DEFAULT_MAX_ENTRIES = 100_000;

    public enum Category {
        CHART, AUDIO, BGA, OTHER;

        public static Category parse(String s) {
            if (s == null) return OTHER;
            return switch (s.trim().toLowerCase(Locale.ROOT)) {
                case "chart" -> CHART;
                case "audio" -> AUDIO;
                case "bga" -> BGA;
                default -> OTHER;
            };
        }

        public String wireValue() {
            return name().toLowerCase(Locale.ROOT);
        }
    }

    public record Limits(long maxPackageDownloadBytes, long maxTotalExtractBytes, long maxSingleFileBytes, int maxEntries) {
        public static final Limits DEFAULT = new Limits(
                DEFAULT_MAX_PACKAGE_DOWNLOAD_BYTES,
                DEFAULT_MAX_TOTAL_EXTRACT_BYTES,
                DEFAULT_MAX_SINGLE_FILE_BYTES,
                DEFAULT_MAX_ENTRIES
        );
    }

    public record ChartEntry(String path, String md5, String sha256, List<String> orgMd5, String orgSha256) {
        public boolean isDiffChart() {
            return !orgMd5.isEmpty() || (orgSha256 != null && !orgSha256.isEmpty());
        }
    }

    public record FileEntry(String path, long fileSize, String sha256, Category category, boolean preserve) {}

    public final int schemaVersion;
    public final String id;
    public final String name;
    public final String version;
    public final String subscription;
    public final List<ChartEntry> charts;
    public final Map<String, FileEntry> files; // keyed by normalized relative path
    public final List<String> cp932Warnings;

    public ChickPkgManifest(
            int schemaVersion,
            String id,
            String name,
            String version,
            String subscription,
            List<ChartEntry> charts,
            Map<String, FileEntry> files,
            List<String> cp932Warnings
    ) {
        this.schemaVersion = schemaVersion;
        this.id = id;
        this.name = name;
        this.version = version;
        this.subscription = subscription;
        this.charts = List.copyOf(charts);
        this.files = Collections.unmodifiableMap(new LinkedHashMap<>(files));
        this.cp932Warnings = List.copyOf(cp932Warnings);
    }

    public boolean isDiffOnlyPackage() {
        return !charts.isEmpty() && charts.stream().allMatch(ChartEntry::isDiffChart);
    }
}
