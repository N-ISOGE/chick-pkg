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
    private static final ThreadLocal<String> CORRELATION = new ThreadLocal<>();
    private static final ThreadLocal<Boolean> SUPPRESSED = new ThreadLocal<>();
    private static final Pattern CONTROLS = Pattern.compile("[\\p{Cc}\\p{Zl}\\p{Zp}\\u202A-\\u202E\\u2066-\\u2069\\u200E\\u200F\\u061C]");
    private static final Pattern QUERY_TOKEN = Pattern.compile("(?i)([?&](?:token|access_token|api_key|auth)=)[^&\\s]+");
    // Header (X-API-Key: v), form (X-API-Key=v) and JSON ("X-API-Key":"v") spellings.
    private static final Pattern API_KEY = Pattern.compile("(?i)(\"?X-API-Key\"?\\s*[:=]\\s*)(?:\"[^\"]*\"|\\S+)");

    private static final Pattern PEM_KEY = Pattern.compile("-----BEGIN [A-Z0-9 ]*PRIVATE KEY-----.*", Pattern.CASE_INSENSITIVE);
    private static final Pattern BEARER = Pattern.compile("(?i)\\bBearer\\s+[^\\s\"',}]+");
    private static final Pattern AUTH_HEADER = Pattern.compile("(?i)\"?Authorization\"?\\s*[:=]\\s*\"?[^\"\\s,}]*(?:\\s+[^\"\\s,}]*)?\"?");
    private static final Pattern PRIV_FIELD = Pattern.compile("(?i)\"?(?:privateKeyPkcs8B64|private_key_pkcs8|private_key)\"?\\s*[:=]\\s*\"?[^\"\\s,}]+\"?");

    private static volatile boolean enabled;
    private static volatile Path logFile;
    private static volatile String mode = "cli";
    private static long droppedLines; // guarded by LOCK

    private DebugLog() {}

    public static void setContext(String ctx) {
        if (ctx == null || ctx.isBlank()) clearContext();
        else CORRELATION.set(ctx);
    }

    public static void clearContext() { CORRELATION.remove(); }

    public static String getContext() { return CORRELATION.get(); }

    public static void configure(Path dataDir, String runMode, boolean enable) {
        synchronized (LOCK) {
            mode = (runMode == null || runMode.isBlank()) ? "cli" : runMode.trim();
            logFile = dataDir == null ? null : dataDir.toAbsolutePath().normalize().resolve("debug.log");
            enabled = enable && logFile != null;
        }
    }

    public static boolean isEnabled() {
        return enabled && SUPPRESSED.get() == null;
    }

    /** Keep a read-only audit, including its Kubo requests, silent without changing other threads. */
    public static java.io.Closeable suppressForCurrentThread() {
        if (SUPPRESSED.get() != null) return () -> {};
        SUPPRESSED.set(true);
        return SUPPRESSED::remove;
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
        if (!isEnabled()) return;
        synchronized (LOCK) {
            if (!enabled || logFile == null) return;
            Path target = logFile;
            try (var ignored = AtomicFiles.acquireLock(target.resolveSibling("debug.log.lock"), 250L, 10L, null)) {
                if (Files.isSymbolicLink(target)) return;
                try {
                    rotateIfNeeded(target);
                } catch (IOException rotateFailed) {
                    // e.g. a reader holds debug.log open on Windows: keep appending past the cap.
                }
                String context = sanitize(getContext());
                String safeEvent = sanitize(event == null ? "event" : event);
                String safeDetail = sanitize(detail);
                String line = Instant.now() + " [" + sanitize(mode) + ":" + PID
                        + (context.isEmpty() ? "" : " " + context) + "] " + safeEvent
                        + (safeDetail.isEmpty() ? "" : " " + safeDetail)
                        + (droppedLines > 0 ? " droppedLines=" + droppedLines : "") + "\n";
                Files.writeString(target, line, StandardCharsets.UTF_8,
                        StandardOpenOption.CREATE, StandardOpenOption.APPEND, LinkOption.NOFOLLOW_LINKS);
                droppedLines = 0;
            } catch (IOException ignored) {
                // Diagnostic logging must never break normal operation; note the loss on the next line.
                droppedLines++;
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
        String flat = CONTROLS.matcher(raw).replaceAll(" ").trim();
        flat = QUERY_TOKEN.matcher(flat).replaceAll("$1[REDACTED]");
        flat = API_KEY.matcher(flat).replaceAll("$1[REDACTED]");
        flat = PEM_KEY.matcher(flat).replaceAll("[REDACTED_KEY]");
        flat = PRIV_FIELD.matcher(flat).replaceAll("private_key=[REDACTED]");
        flat = AUTH_HEADER.matcher(flat).replaceAll("Authorization=[REDACTED]");
        flat = BEARER.matcher(flat).replaceAll("Bearer [REDACTED]");
        return flat.length() <= MAX_LINE_CHARS ? flat : flat.substring(0, MAX_LINE_CHARS) + "...";
    }
}
