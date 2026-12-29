package chickpkg.util;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.time.Instant;
import java.util.regex.Pattern;

/**
 * Lightweight opt-in diagnostic file logger ({@code <dataDir>/debug.log}).
 * Zero external dependencies, zero I/O when disabled, 2 MiB single-file rotation,
 * and automatic redaction of private keys and bearer/authorization headers.
 */
public final class DebugLog {
    public static final long MAX_BYTES = 2L * 1024L * 1024L;
    public static final long SLOW_THRESHOLD_MS = 500L;
    private static final int MAX_LINE_CHARS = 600;
    private static final long PID = ProcessHandle.current().pid();
    private static final Object LOCK = new Object();

    private static final Pattern PEM_KEY = Pattern.compile("-----BEGIN [A-Z0-9 ]*PRIVATE KEY-----.*", Pattern.CASE_INSENSITIVE);
    private static final Pattern BEARER = Pattern.compile("(?i)\\bBearer\\s+[^\\s\"',}]+");
    private static final Pattern AUTH_HEADER = Pattern.compile("(?i)\"?Authorization\"?\\s*[:=]\\s*\"?[^\"\\s,}]*(?:\\s+[^\"\\s,}]*)?\"?");
    private static final Pattern PRIV_FIELD = Pattern.compile("(?i)\"?(?:privateKeyPkcs8B64|private_key_pkcs8|private_key)\"?\\s*[:=]\\s*\"?[^\"\\s,}]+\"?");

    private static volatile boolean enabled;
    private static volatile Path logFile;
    private static volatile String mode = "cli";

    private DebugLog() {}

    public static void configure(Path dataDir, String runMode, boolean enable) {
        synchronized (LOCK) {
            mode = (runMode == null || runMode.isBlank()) ? "cli" : runMode.trim();
            logFile = dataDir == null ? null : dataDir.toAbsolutePath().normalize().resolve("debug.log");
            enabled = enable && logFile != null;
        }
    }

    public static boolean isEnabled() {
        return enabled;
    }

    public static Path currentLogFile() {
        return logFile;
    }

    public static void log(String event, String detail) {
        if (!enabled) return;
        write(event, detail);
    }

    public static void logElapsed(String event, long startNanos, String detail) {
        if (!enabled) return;
        long ms = Math.max(0L, (System.nanoTime() - startNanos) / 1_000_000L);
        String msg = (detail == null || detail.isBlank()) ? "elapsedMs=" + ms : detail + " elapsedMs=" + ms;
        write(event, msg);
    }

    public static void logError(String event, long startNanos, Throwable error) {
        if (!enabled) return;
        long ms = startNanos > 0 ? Math.max(0L, (System.nanoTime() - startNanos) / 1_000_000L) : -1L;
        String cls = error == null ? "UnknownError" : error.getClass().getSimpleName();
        String msg = error == null || error.getMessage() == null ? "" : error.getMessage();
        String detail = "err=" + cls + (msg.isBlank() ? "" : ":" + msg) + (ms >= 0 ? " elapsedMs=" + ms : "");
        write(event, detail);
    }

    public static void logError(String event, Throwable error) {
        logError(event, 0L, error);
    }

    private static void write(String event, String detail) {
        synchronized (LOCK) {
            if (!enabled || logFile == null) return;
            try {
                Path target = logFile;
                if (Files.isSymbolicLink(target)) return;
                if (target.getParent() != null) Files.createDirectories(target.getParent());
                rotateIfNeeded(target);
                String safeEvent = sanitize(event == null ? "event" : event);
                String safeDetail = sanitize(detail == null ? "" : detail);
                String line = Instant.now() + " [" + mode + ":" + PID + "] " + safeEvent
                        + (safeDetail.isEmpty() ? "" : " " + safeDetail) + "\n";
                Files.writeString(target, line, StandardCharsets.UTF_8,
                        StandardOpenOption.CREATE, StandardOpenOption.APPEND);
            } catch (IOException ignored) {
                // Diagnostic logging must never break normal operation.
            }
        }
    }

    private static void rotateIfNeeded(Path target) throws IOException {
        if (!Files.isRegularFile(target, LinkOption.NOFOLLOW_LINKS)) return;
        if (Files.size(target) < MAX_BYTES) return;
        Path rotated = target.resolveSibling(target.getFileName() + ".1");
        if (Files.isSymbolicLink(rotated)) return;
        try {
            Files.move(target, rotated, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
        } catch (AtomicMoveNotSupportedException e) {
            Files.move(target, rotated, StandardCopyOption.REPLACE_EXISTING);
        }
    }

    public static String sanitize(String raw) {
        if (raw == null || raw.isEmpty()) return "";
        String flat = raw.replace('\r', ' ').replace('\n', ' ').replaceAll("\\p{Cntrl}", " ").trim();
        flat = PEM_KEY.matcher(flat).replaceAll("[REDACTED_KEY]");
        flat = PRIV_FIELD.matcher(flat).replaceAll("private_key=[REDACTED]");
        flat = AUTH_HEADER.matcher(flat).replaceAll("Authorization=[REDACTED]");
        flat = BEARER.matcher(flat).replaceAll("Bearer [REDACTED]");
        return flat.length() <= MAX_LINE_CHARS ? flat : flat.substring(0, MAX_LINE_CHARS) + "...";
    }
}
