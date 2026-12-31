package chickpkg.pkg;

import java.util.*;

/**
 * In-memory package file/chart descriptor derived from {@link ChickPkgIndex} and {@link ChickPkgToml}.
 * Legacy {@code chick-pkg.json} parsing and {@code bmz-player} extraction caps ({@code Limits}) are retired
 * in v0.1.0; payload transfer, sizing, and block deduplication are delegated to Kubo streaming/MFS/blockstore.
 */
public final class ChickPkgManifest {
    public static final int SCHEMA_VERSION = 1;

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
