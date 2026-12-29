package chickpkg.util;

import java.io.Closeable;
import java.io.IOException;
import java.io.InterruptedIOException;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.channels.FileLock;
import java.nio.channels.OverlappingFileLockException;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.locks.ReentrantLock;
import java.util.function.BooleanSupplier;

/**
 * Leaf atomic-file, NTFS backoff retry, and multi-tier (L1 IPNS -> L0 transfer -> metadata)
 * two-level (in-JVM + cross-process) data-directory lock helpers.
 * Zero domain dependencies (depends only on JDK and {@link DebugLog}).
 *
 * <p>Lock ordering invariant: a thread that needs multiple locks must ALWAYS acquire them in strict
 * order: L1 IPNS lock ({@code locks/ipns-<id>.lock}) -> L0 transfer lock ({@code chick-pkg.lock}) ->
 * metadata lock ({@code chick-pkg.meta.lock}).</p>
 */
public final class AtomicFiles {
    public static final String METADATA_LOCK_FILE = "chick-pkg.meta.lock";
    public static final String TRANSFER_LOCK_FILE = "chick-pkg.lock";
    public static final long DEFAULT_LOCK_WAIT_MS = 2_000L;
    public static final long DEFAULT_LOCK_STEP_MS = 25L;
    public static final long DEFAULT_METADATA_LOCK_TIMEOUT_MS = 5_000L;
    public static final long DEFAULT_TRANSFER_LOCK_TIMEOUT_MS = DEFAULT_LOCK_WAIT_MS;

    private static final long[] NTFS_BACKOFF_MS = { 50, 100, 200, 400, 800 };
    private static final long INITIAL_RETRY_BACKOFF_MS = 10L;
    private static final long MAX_RETRY_BACKOFF_MS = 100L;
    private static final long CANCEL_POLL_SLICE_MS = 50L;

    private static final ConcurrentHashMap<Path, LockEntry> JVM_LOCKS = new ConcurrentHashMap<>();
    private static final ThreadLocal<Integer> L0_HELD = ThreadLocal.withInitial(() -> 0);
    private static final ThreadLocal<Integer> META_HELD = ThreadLocal.withInitial(() -> 0);

    private static final class LockEntry {
        final ReentrantLock lock = new ReentrantLock();
        int waitersOrHolders;
    }

    @FunctionalInterface
    public interface LockCanceller {
        void throwIfCancelled() throws IOException;
    }

    public static final class LockBusyException extends IOException {
        private final boolean local;

        private LockBusyException(Path file, boolean local) {
            super("Another chick-pkg operation is already in progress" + (local ? " in this JVM" : " (" + file + ")"));
            this.local = local;
        }

        private LockBusyException(String message, boolean local, Throwable cause) {
            super(message, cause);
            this.local = local;
        }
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

    public static Closeable acquireLock(Path lockFile, long maxWaitMs, long stepMs, BooleanSupplier cancelled)
            throws IOException {
        if (maxWaitMs < 0 || stepMs <= 0) throw new IllegalArgumentException("Invalid lock wait interval");
        Files.createDirectories(lockFile.toAbsolutePath().getParent());
        FileChannel channel = FileChannel.open(lockFile, StandardOpenOption.CREATE, StandardOpenOption.WRITE);
        long start = System.nanoTime();
        try {
            while (true) {
                if (Thread.currentThread().isInterrupted() || (cancelled != null && cancelled.getAsBoolean()))
                    throw new InterruptedIOException("Cancelled waiting for " + lockFile.getFileName());
                boolean local = false;
                try {
                    FileLock lock = channel.tryLock();
                    if (lock != null) return () -> {
                        try { lock.release(); } finally { channel.close(); }
                    };
                } catch (OverlappingFileLockException busy) {
                    local = true;
                }
                long remaining = maxWaitMs - TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - start);
                if (remaining <= 0) throw new LockBusyException(lockFile, local);
                try {
                    Thread.sleep(Math.min(stepMs, remaining));
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    throw new InterruptedIOException("Interrupted waiting for " + lockFile.getFileName());
                }
            }
        } catch (IOException | RuntimeException | Error failure) {
            try { channel.close(); } catch (IOException close) { failure.addSuppressed(close); }
            throw failure;
        }
    }

    public static Closeable acquireMetadataLock(Path dataDir) throws IOException {
        return acquireMetadataLock(dataDir, DEFAULT_METADATA_LOCK_TIMEOUT_MS, null);
    }

    public static Closeable acquireMetadataLock(Path dataDir, long timeoutMs) throws IOException {
        return acquireMetadataLock(dataDir, timeoutMs, null);
    }

    public static Closeable acquireMetadataLock(Path dataDir, long timeoutMs, LockCanceller cancel) throws IOException {
        Closeable lock = acquireScopedLock(dataDir, METADATA_LOCK_FILE, timeoutMs, cancel);
        META_HELD.set(META_HELD.get() + 1);
        final AtomicBoolean closed = new AtomicBoolean(false);
        return () -> {
            if (!closed.compareAndSet(false, true)) return;
            try {
                lock.close();
            } finally {
                int depth = META_HELD.get() - 1;
                if (depth <= 0) META_HELD.remove();
                else META_HELD.set(depth);
            }
        };
    }

    public static Closeable acquireTransferLock(Path dataDir) throws IOException {
        return acquireTransferLock(dataDir, DEFAULT_TRANSFER_LOCK_TIMEOUT_MS, null);
    }

    public static Closeable acquireTransferLock(Path dataDir, long timeoutMs) throws IOException {
        return acquireTransferLock(dataDir, timeoutMs, null);
    }

    /** L0 transfer lock must be closed on the acquiring thread. */
    public static Closeable acquireTransferLock(Path dataDir, long timeoutMs, LockCanceller cancel) throws IOException {
        Path normDir = dataDir.toAbsolutePath().normalize();
        LockEntry metaEntry = JVM_LOCKS.get(normDir.resolve(METADATA_LOCK_FILE));
        if (metaEntry != null && metaEntry.lock.isHeldByCurrentThread()) {
            throw new IllegalStateException(
                    "Lock order violation: transfer lock cannot be acquired while holding metadata lock (" + normDir + ")");
        }
        Closeable lock = acquireScopedLock(normDir, TRANSFER_LOCK_FILE, timeoutMs, cancel);
        L0_HELD.set(L0_HELD.get() + 1);
        final AtomicBoolean closed = new AtomicBoolean(false);
        return () -> {
            if (!closed.compareAndSet(false, true)) return;
            try {
                lock.close();
            } finally {
                int depth = L0_HELD.get() - 1;
                if (depth <= 0) L0_HELD.remove();
                else L0_HELD.set(depth);
            }
        };
    }

    /** Compatibility alias for {@link #acquireTransferLock(Path)}. */
    public static Closeable acquireDataLock(Path dataDir) throws IOException {
        return acquireDataLock(dataDir, DEFAULT_LOCK_WAIT_MS, null);
    }

    /** L0 must be closed on the acquiring thread. */
    public static Closeable acquireDataLock(Path dataDir, long maxWaitMs, BooleanSupplier cancelled) throws IOException {
        LockCanceller canceller = cancelled == null ? null : () -> {
            if (Thread.currentThread().isInterrupted() || cancelled.getAsBoolean()) {
                throw new InterruptedIOException("Cancelled waiting for " + TRANSFER_LOCK_FILE);
            }
        };
        return acquireTransferLock(dataDir, maxWaitMs, canceller);
    }

    public static Closeable acquireIpnsLock(Path dataDir, String ipnsId, BooleanSupplier cancelled) throws IOException {
        if (L0_HELD.get() > 0 || META_HELD.get() > 0)
            throw new IllegalStateException("Lock hierarchy violation: cannot acquire L1 IPNS lock while holding L0 data lock");
        String safeId = ipnsId;
        if (!ipnsId.matches("[A-Za-z0-9_-]{1,80}")) {
            try {
                safeId = HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256")
                        .digest(ipnsId.getBytes(StandardCharsets.UTF_8)));
            } catch (NoSuchAlgorithmException impossible) {
                throw new AssertionError(impossible);
            }
        }
        Path file = dataDir.resolve("locks").resolve("ipns-" + safeId + ".lock");
        return acquireLock(file, Long.MAX_VALUE / 2, 250L, cancelled);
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
                throw new LockBusyException(
                        "Another chick-pkg operation is already in progress in this JVM (" + lockFile.getFileName() + ")",
                        true, null);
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
                    throw new LockBusyException("Timed out after " + clampedTimeoutMs
                            + "ms waiting for chick-pkg lock; another chick-pkg operation is already in progress in this JVM ("
                            + lockFile.getFileName() + ")", true, null);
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
                    throw new InterruptedIOException("Interrupted waiting for chick-pkg lock (" + lockFile.getFileName() + ")");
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
                            throw new LockBusyException(
                                    "Another chick-pkg operation is already in progress in this JVM (" + lockFile.getFileName() + ")",
                                    true, ex);
                        }
                    }
                    if (fileLock != null) {
                        break;
                    }
                    long remainingNanos = deadline - System.nanoTime();
                    if (remainingNanos <= 0L) {
                        DebugLog.log("lock.contention", "kind=" + (overlapping ? "in_jvm" : "cross_proc")
                                + " file=" + lockFile.getFileName());
                        throw new LockBusyException("Timed out after " + clampedTimeoutMs
                                + "ms waiting for chick-pkg lock; another chick-pkg operation is already in progress ("
                                + lockFile + ")", overlapping, null);
                    }
                    long sleepMs = Math.min(backoffMs, Math.max(1L, TimeUnit.NANOSECONDS.toMillis(remainingNanos)));
                    if (cancel != null) {
                        sleepMs = Math.min(sleepMs, CANCEL_POLL_SLICE_MS);
                    }
                    try {
                        Thread.sleep(sleepMs);
                    } catch (InterruptedException ie) {
                        Thread.currentThread().interrupt();
                        throw new InterruptedIOException("Interrupted waiting for chick-pkg lock (" + lockFile.getFileName() + ")");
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
