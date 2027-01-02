package chickpkg.pkg;

import chickpkg.json.JsonCodec;
import chickpkg.toml.TomlCodec;
import chickpkg.util.DebugLog;

import java.io.IOException;
import java.nio.channels.Channels;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.util.*;
import java.util.regex.Pattern;

/**
 * Builds a redacted support report. Strictly read-only: takes no locks, runs no recovery, changes nothing in the
 * data directory or on the Kubo node, and uploads nothing. Every field is copied explicitly, so raw configuration,
 * state, journal, key or HTTP response text never reaches the output.
 */
public final class DiagnosticExporter {
    public static final int MAX_LOG_LINES = 200;
    private static final int MAX_LOG_BYTES = 64 * 1024;
    /** Gradle project version, used because the JAR manifest has no Implementation-Version. */
    private static final String FALLBACK_VERSION = "0.1.0";
    private static final Pattern PEM_BEGIN = Pattern.compile("(?i)-----BEGIN [A-Z0-9 ]*PRIVATE KEY-----\\s*$");
    private static final Pattern PEM_END = Pattern.compile("(?i)-----END [A-Z0-9 ]*PRIVATE KEY-----");
    private static final Pattern LOG_ENTRY = Pattern.compile("^\\d{4}-\\d{2}-\\d{2}T");

    private DiagnosticExporter() {}

    public static Map<String, Object> export(Path dataDir, Path gameBaseDir) {
        ChickPkgConfig cfg = loadConfig(dataDir);

        var policy = new LinkedHashMap<String, Object>();
        policy.put("seeding", cfg.seeding.name());
        policy.put("include_bga", cfg.includeBga);
        policy.put("preserve_orig", cfg.preserveOrig);
        policy.put("debug_log", cfg.debugLog);

        var out = new LinkedHashMap<String, Object>();
        out.put("ok", true);
        out.put("version", Objects.requireNonNullElse(
                DiagnosticExporter.class.getPackage().getImplementationVersion(), FALLBACK_VERSION));
        out.put("os", Map.of("name", System.getProperty("os.name", ""),
                "version", System.getProperty("os.version", ""), "arch", System.getProperty("os.arch", "")));
        out.put("policy", policy);
        out.put("reconcile", reconcile(dataDir, gameBaseDir));
        out.put("journal", journal(dataDir.resolve("tx.journal")));
        out.put("debugLogTail", logTail(dataDir.resolve("debug.log"), cfg.kuboBearerToken, cfg.authTokenEnv));
        return out;
    }

    /** Resolve the existing parent before the audit. Never create directories or follow a final link. */
    public static Path checkTarget(Path dataDir, String target) throws IOException {
        if (target.isBlank()) throw new IOException("--out requires a file path");
        Path file;
        try {
            file = Path.of(target).toAbsolutePath();
        } catch (InvalidPathException invalid) {
            throw new IOException("Invalid --out path");
        }
        if (file.getParent() == null || Files.exists(file, LinkOption.NOFOLLOW_LINKS))
            throw new IOException("--out must not already exist");
        if (file.normalize().startsWith(dataDir.toAbsolutePath().normalize()))
            throw new IOException("--out must be outside dataDir");
        Path parent;
        Path root;
        try {
            parent = file.getParent().toRealPath();
            root = Files.notExists(dataDir, LinkOption.NOFOLLOW_LINKS)
                    ? dataDir.toFile().getCanonicalFile().toPath() : dataDir.toRealPath();
        } catch (IOException unavailable) {
            throw new IOException("Cannot resolve --out parent or dataDir");
        }
        Path actual = parent.resolve(file.getFileName());
        if (actual.startsWith(root)) throw new IOException("--out must be outside dataDir");
        return actual;
    }

    public static void write(Path file, Map<String, Object> report) throws IOException {
        // A concurrent writer may have created the file while Kubo was being queried.
        try {
            Files.writeString(file, JsonCodec.stringify(report) + "\n", StandardCharsets.UTF_8,
                    StandardOpenOption.CREATE_NEW, StandardOpenOption.WRITE);
        } catch (FileAlreadyExistsException exists) {
            throw new IOException("--out must not already exist");
        } catch (IOException failure) {
            throw new IOException("Cannot write --out file");
        }
    }

    /** An invalid [kubo] or [[subscriptions]] table must not hide the policy section. */
    private static ChickPkgConfig loadConfig(Path dataDir) {
        try {
            return ChickPkgConfig.load(dataDir);
        } catch (IOException | RuntimeException invalid) {
            // Recover the policy and token reference separately, without exposing validation errors.
        }
        Map<String, Object> root;
        try {
            Path file = dataDir.resolve("config.toml");
            if (!Files.isRegularFile(file, LinkOption.NOFOLLOW_LINKS)) return new ChickPkgConfig();
            root = TomlCodec.parse(Files.readString(file, StandardCharsets.UTF_8));
        } catch (IOException | RuntimeException unreadable) {
            return new ChickPkgConfig();
        }
        ChickPkgConfig cfg;
        try {
            cfg = ChickPkgConfig.fromMap(Map.of("policy", root.getOrDefault("policy", Map.of())));
        } catch (IOException | RuntimeException invalidPolicy) {
            cfg = new ChickPkgConfig();
        }
        // Resolve only the validated environment reference, independently of endpoint and policy validation.
        if (root.get("kubo") instanceof Map<?, ?> kubo) {
            try {
                cfg.loadAuthToken(kubo);
            } catch (IOException | SecurityException unavailable) {
                // Never include the environment name, token or validation error in the report.
            }
        }
        return cfg;
    }

    private static Map<String, Object> reconcile(Path dataDir, Path gameBaseDir) {
        var packages = new ArrayList<Map<String, Object>>();
        var published = new ArrayList<Map<String, Object>>();
        String node = PackageService.NodeReconcileState.KUBO_OFFLINE.name();
        String peerId = "";
        PackageService.ReconcileReport report = null;
        try {
            report = new PackageService(dataDir, gameBaseDir).reconcileReadOnly(null);
        } catch (IOException | RuntimeException unavailable) {
            // The audit can fail before reaching Kubo, e.g. when config.toml is invalid.
            try {
                var state = ChickPkgConfig.State.loadSnapshot(dataDir);
                for (var p : state.packages.values())
                    packages.add(packageEntry(p.id, p.installedScope, p.lastCid, List.of()));
                for (var p : state.published.values())
                    published.add(publicationEntry(p.id, p.cid, List.of()));
            } catch (IOException | RuntimeException unreadable) {
                // Never include parser messages or raw state.
            }
        }
        if (report != null) {
            node = report.nodeState().name();
            peerId = shorten(report.peerId());
            for (var p : report.packages())
                packages.add(packageEntry(p.id(), p.installedScope(), p.lastCid(), drifts(p.drifts(), p.localDrift())));
            for (var p : report.published())
                published.add(publicationEntry(p.id(), p.cid(), drifts(p.drifts(), p.localDrift())));
        }
        return Map.of("nodeState", node, "peerId", peerId, "packages", packages, "published", published);
    }

    private static Map<String, Object> packageEntry(String id, String scope, String cid, List<String> drifts) {
        return Map.of("id", DebugLog.sanitize(id), "installedScope", PackageService.wireInstalledScope(scope, cid),
                "lastCid", shorten(cid), "drifts", drifts);
    }

    private static Map<String, Object> publicationEntry(String id, String cid, List<String> drifts) {
        return Map.of("id", DebugLog.sanitize(id), "cid", shorten(cid), "drifts", drifts);
    }

    private static List<String> drifts(Set<PackageService.DriftKind> kinds, boolean localDrift) {
        var names = new ArrayList<String>();
        for (var kind : kinds) names.add(kind.name());
        if (localDrift) names.add("LOCAL_DRIFT");
        return names;
    }

    private static String shorten(String id) {
        String clean = DebugLog.sanitize(id);
        return clean.length() <= 17 ? clean : clean.substring(0, 8) + "..." + clean.substring(clean.length() - 6);
    }

    private static Map<String, Object> journal(Path file) {
        if (Files.notExists(file, LinkOption.NOFOLLOW_LINKS)) return Map.of("present", false);
        if (Files.isRegularFile(file, LinkOption.NOFOLLOW_LINKS)) {
            try {
                var tx = WalUpdater.parseJournal(Files.readString(file, StandardCharsets.UTF_8));
                return Map.of("present", true, "valid", true, "kind", tx.getOrDefault("kind", "apply"),
                        "stage", tx.get("stage"));
            } catch (NoSuchFileException finished) {
                return Map.of("present", false);
            } catch (IOException | RuntimeException corrupt) {
                // Omit the parser message, which can contain journal data.
            }
        }
        return Map.of("present", true, "valid", false);
    }

    private static List<String> logTail(Path file, String token, String envName) {
        String text;
        try {
            if (!Files.isRegularFile(file, LinkOption.NOFOLLOW_LINKS)) return List.of();
            try (var ch = Files.newByteChannel(file, Set.of(StandardOpenOption.READ, LinkOption.NOFOLLOW_LINKS))) {
                // One look-behind byte distinguishes a complete first line from a cut one.
                long start = Math.max(0L, ch.size() - MAX_LOG_BYTES - 1);
                ch.position(start);
                byte[] bytes = Channels.newInputStream(ch).readNBytes(MAX_LOG_BYTES + 1);
                text = new String(bytes, StandardCharsets.UTF_8);
                if (start > 0 || bytes.length > MAX_LOG_BYTES) {
                    // A line cut in the middle can lose the marker that redaction looks for.
                    int newline = text.indexOf('\n');
                    text = newline < 0 ? "" : text.substring(newline + 1);
                }
            }
        } catch (IOException | RuntimeException unreadable) {
            return List.of();
        }
        var lines = new ArrayList<String>();
        boolean inKey = false;
        for (String raw : text.lines().toList()) {
            if (PEM_END.matcher(raw).find()) {
                // Without its BEGIN line, the preceding non-entry lines may be key material.
                while (!inKey && !lines.isEmpty() && !LOG_ENTRY.matcher(lines.get(lines.size() - 1)).find())
                    lines.remove(lines.size() - 1);
                inKey = false;
                lines.add("[REDACTED_KEY]");
                continue;
            }
            if (inKey && !LOG_ENTRY.matcher(raw).find()) continue;
            inKey = PEM_BEGIN.matcher(raw).find();
            if (!token.isBlank()) raw = raw.replace(token, "[REDACTED]");
            if (!envName.isBlank()) raw = raw.replace(envName, "[REDACTED]");
            String line = DebugLog.sanitize(raw);
            if (!line.isEmpty()) lines.add(line);
        }
        // Redaction can expand short values. Count the sanitized UTF-8 lines and their separators.
        int first = lines.size();
        int remaining = MAX_LOG_BYTES;
        while (first > 0 && lines.size() - first < MAX_LOG_LINES) {
            int bytes = lines.get(first - 1).getBytes(StandardCharsets.UTF_8).length;
            if (first < lines.size()) bytes++;
            if (bytes > remaining) break;
            remaining -= bytes;
            first--;
        }
        return List.copyOf(lines.subList(first, lines.size()));
    }
}
