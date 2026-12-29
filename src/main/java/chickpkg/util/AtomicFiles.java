package chickpkg.util;

import java.io.Closeable;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.channels.FileLock;
import java.nio.channels.OverlappingFileLockException;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.locks.ReentrantLock;

/**
 * Leaf atomic-file, NTFS backoff retry, and two-level (in-JVM + cross-process) data-directory lock helpers.
 * Zero domain dependencies (depends only on JDK and {@link DebugLog}).
 *
 * <p>Lock ordering invariant: a thread that needs both locks must ALWAYS acquire the transfer lock
 * ({@code chick-pkg.lock}) before the metadata lock ({@code chick-pkg.meta.lock}).</p>
 */
public final class AtomicFiles {
    public static final String METADATA_LOCK_FILE = "chick-pkg.meta.lock";
    public static final String TRANSFER_LOCK_FILE = "chick-pkg.lock";
    public static final long DEFAULT_METADATA_LOCK_TIMEOUT_MS = 5_000L;
    public static final long DEFAULT_TRANSFER_LOCK_TIMEOUT_MS = 5_000L;

    private static final long[] NTFS_BACKOFF_MS = { 50, 100, 200, 400, 800 };
    private static final long INITIAL_RETRY_BACKOFF_MS = 10L;
    private static final long MAX_RETRY_BACKOFF_MS = 100L;
    private static final long CANCEL_POLL_SLICE_MS = 50L;

    private static final ConcurrentHashMap<Path, LockEntry> JVM_LOCKS = new ConcurrentHashMap<>();

    private static final class LockEntry {
        final ReentrantLock lock = new ReentrantLock();
        int waitersOrHolders;
    }

    @FunctionalInterface
    public interface LockCanceller {
        void throwIfCancelled() throws IOException;
    }

    private AtomicFiles() {}

    public static void writeAtomicDurable(Path target, String content) throws IOException {
        Files.createDirectories(target.getParent());
        Path tmp = target.resolveSibling(target.getFileName() + ".tmp." + UUID.randomUUID());
        byte[] bytes = content.getBytes(StandardCharsets.UTF_8);
        try {
            try (FileChannel ch = FileChannel.open(tmp,
                    StandardOpenOption.CREATE_NEW, StandardOpenOption.WRITE)) {
                ByteBuffer bb = ByteBuffer.wrap(bytes);
                while (bb.hasRemaining()) ch.write(bb);
                ch.force(true);
            }
            moveWithBackoff(tmp, target);
        } finally {
            deleteWithBackoff(tmp);
        }
    }

    public static void moveWithBackoff(Path src, Path dst) throws IOException {
        retryNtfs(() -> {
            try {
                Files.move(src, dst, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
            } catch (AtomicMoveNotSupportedException ex) {
                Files.move(src, dst, StandardCopyOption.REPLACE_EXISTING);
            }
        });
    }

    public static void copyWithBackoff(Path src, Path dst) throws IOException {
        retryNtfs(() -> Files.copy(src, dst, StandardCopyOption.REPLACE_EXISTING));
    }

    public static boolean deleteWithBackoff(Path target) throws IOException {
        boolean[] deleted = {false};
        retryNtfs(() -> deleted[0] = Files.deleteIfExists(target));
        return deleted[0];
    }

    @FunctionalInterface
    private interface IoOp { void run() throws IOException; }

    private static void retryNtfs(IoOp op) throws IOException {
        IOException last = null;
        for (int attempt = 0; attempt <= NTFS_BACKOFF_MS.length; attempt++) {
            try {
                op.run();
                return;
            } catch (FileSystemException e) {
                last = e;
                if (attempt == NTFS_BACKOFF_MS.length) break;
                try {
                    Thread.sleep(NTFS_BACKOFF_MS[attempt]);
                } catch (InterruptedException ie) {
                    Thread.currentThread().interrupt();
                    throw new IOException("Interrupted during NTFS backoff retry", ie);
                }
            }
        }
        throw last;
    }

    public static Closeable acquireMetadataLock(Path dataDir) throws IOException {
        return acquireMetadataLock(dataDir, DEFAULT_METADATA_LOCK_TIMEOUT_MS, null);
    }

    public static Closeable acquireMetadataLock(Path dataDir, long timeoutMs) throws IOException {
        return acquireMetadataLock(dataDir, timeoutMs, null);
    }

    public static Closeable acquireMetadataLock(Path dataDir, long timeoutMs, LockCanceller cancel) throws IOException {
        return acquireScopedLock(dataDir, METADATA_LOCK_FILE, timeoutMs, cancel);
    }

    public static Closeable acquireTransferLock(Path dataDir) throws IOException {
        return acquireTransferLock(dataDir, DEFAULT_TRANSFER_LOCK_TIMEOUT_MS, null);
    }

    public static Closeable acquireTransferLock(Path dataDir, long timeoutMs) throws IOException {
        return acquireTransferLock(dataDir, timeoutMs, null);
    }

    public static Closeable acquireTransferLock(Path dataDir, long timeoutMs, LockCanceller cancel) throws IOException {
        Path normDir = dataDir.toAbsolutePath().normalize();
        LockEntry metaEntry = JVM_LOCKS.get(normDir.resolve(METADATA_LOCK_FILE));
        if (metaEntry != null && metaEntry.lock.isHeldByCurrentThread()) {
            throw new IllegalStateException(
                    "Lock order violation: transfer lock cannot be acquired while holding metadata lock (" + normDir + ")");
        }
        return acquireScopedLock(normDir, TRANSFER_LOCK_FILE, timeoutMs, cancel);
    }

    /** Compatibility alias for {@link #acquireTransferLock(Path)}. */
    public static Closeable acquireDataLock(Path dataDir) throws IOException {
        return acquireTransferLock(dataDir);
    }

    private static LockEntry retainEntry(Path lockFile) {
        return JVM_LOCKS.compute(lockFile, (k, existing) -> {
            LockEntry entry = existing != null ? existing : new LockEntry();
            entry.waitersOrHolders++;
            return entry;
        });
    }

    private static void releaseEntry(Path lockFile, LockEntry entry) {
        JVM_LOCKS.computeIfPresent(lockFile, (k, existing) -> {
            if (existing != entry) return existing;
            existing.waitersOrHolders--;
            return existing.waitersOrHolders <= 0 ? null : existing;
        });
    }

    private static Closeable acquireScopedLock(Path dataDir, String lockFileName, long timeoutMs,
            LockCanceller cancel) throws IOException {
        Path normDir = dataDir.toAbsolutePath().normalize();
        Files.createDirectories(normDir);
        Path lockFile = normDir.resolve(lockFileName);
        long clampedTimeoutMs = Math.max(0L, timeoutMs);
        long deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(clampedTimeoutMs);
        if (cancel != null) cancel.throwIfCancelled();

        LockEntry entry = retainEntry(lockFile);
        boolean jvmLocked = false;
        try {
            if (entry.lock.isHeldByCurrentThread()) {
                DebugLog.log("lock.contention", "kind=in_jvm file=" + lockFile.getFileName());
                throw new IOException("Another chick-pkg operation is already in progress in this JVM ("
                        + lockFile.getFileName() + ")");
            }
            while (true) {
                if (cancel != null) cancel.throwIfCancelled();
                long remainingNanos = deadline - System.nanoTime();
                if (remainingNanos <= 0L) {
                    if (entry.lock.tryLock()) {
                        jvmLocked = true;
                        break;
                    }
                    DebugLog.log("lock.contention", "kind=in_jvm file=" + lockFile.getFileName());
                    throw new IOException("Timed out after " + clampedTimeoutMs
                            + "ms waiting for chick-pkg lock; another chick-pkg operation is already in progress in this JVM ("
                            + lockFile.getFileName() + ")");
                }
                long sliceNanos = cancel == null
                        ? remainingNanos
                        : Math.min(remainingNanos, TimeUnit.MILLISECONDS.toNanos(CANCEL_POLL_SLICE_MS));
                try {
                    if (entry.lock.tryLock(sliceNanos, TimeUnit.NANOSECONDS)) {
                        jvmLocked = true;
                        break;
                    }
                } catch (InterruptedException ie) {
                    Thread.currentThread().interrupt();
                    throw new IOException("Interrupted waiting for chick-pkg lock (" + lockFile.getFileName() + ")", ie);
                }
            }

            FileChannel ch = FileChannel.open(lockFile, StandardOpenOption.CREATE, StandardOpenOption.WRITE);
            FileLock fileLock = null;
            long backoffMs = INITIAL_RETRY_BACKOFF_MS;
            try {
                while (true) {
                    if (cancel != null) cancel.throwIfCancelled();
                    boolean overlapping = false;
                    try {
                        fileLock = ch.tryLock();
                    } catch (OverlappingFileLockException ex) {
                        overlapping = true;
                        if (System.nanoTime() >= deadline) {
                            DebugLog.log("lock.contention", "kind=in_jvm file=" + lockFile.getFileName());
                            throw new IOException("Another chick-pkg operation is already in progress in this JVM ("
                                    + lockFile.getFileName() + ")", ex);
                        }
                    }
                    if (fileLock != null) {
                        break;
                    }
                    long remainingNanos = deadline - System.nanoTime();
                    if (remainingNanos <= 0L) {
                        DebugLog.log("lock.contention", "kind=" + (overlapping ? "in_jvm" : "cross_proc")
                                + " file=" + lockFile.getFileName());
                        throw new IOException("Timed out after " + clampedTimeoutMs
                                + "ms waiting for chick-pkg lock; another chick-pkg operation is already in progress ("
                                + lockFile + ")");
                    }
                    long sleepMs = Math.min(backoffMs, Math.max(1L, TimeUnit.NANOSECONDS.toMillis(remainingNanos)));
                    if (cancel != null) {
                        sleepMs = Math.min(sleepMs, CANCEL_POLL_SLICE_MS);
                    }
                    try {
                        Thread.sleep(sleepMs);
                    } catch (InterruptedException ie) {
                        Thread.currentThread().interrupt();
                        throw new IOException("Interrupted waiting for chick-pkg lock (" + lockFile.getFileName() + ")", ie);
                    }
                    backoffMs = Math.min(MAX_RETRY_BACKOFF_MS, backoffMs * 2L);
                }
            } catch (IOException | RuntimeException ex) {
                try {
                    ch.close();
                } catch (IOException suppressed) {
                    ex.addSuppressed(suppressed);
                }
                throw ex;
            }

            final FileLock acquiredLock = fileLock;
            final AtomicBoolean closed = new AtomicBoolean(false);
            return () -> {
                if (!closed.compareAndSet(false, true)) return;
                try {
                    try {
                        acquiredLock.release();
                    } finally {
                        ch.close();
                    }
                } finally {
                    entry.lock.unlock();
                    releaseEntry(lockFile, entry);
                }
            };
        } catch (Throwable t) {
            if (jvmLocked) entry.lock.unlock();
            releaseEntry(lockFile, entry);
            throw t;
        }
    }
}
