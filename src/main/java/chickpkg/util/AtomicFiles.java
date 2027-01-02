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
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.TimeUnit;
import java.util.function.BooleanSupplier;

/**
 * Leaf atomic-file, NTFS backoff retry, and cross-process data-directory lock helpers.
 * Zero domain dependencies (depends only on JDK and {@link DebugLog}).
 */
public final class AtomicFiles {
    private static final long[] NTFS_BACKOFF_MS = { 50, 100, 200, 400, 800 };
    public static final long DEFAULT_LOCK_WAIT_MS = 2_000L;
    public static final long DEFAULT_LOCK_STEP_MS = 25L;
    // Each entry represents one held OS lock. Different directories/keys can nest.
    private static final ThreadLocal<Set<Path>> L0_HELD = new ThreadLocal<>();
    private static final ThreadLocal<Set<Path>> WAL_HELD = new ThreadLocal<>();
    private static final ThreadLocal<Set<Path>> IPNS_HELD = new ThreadLocal<>();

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

    public static final class LockBusyException extends IOException {
        private final boolean local;

        private LockBusyException(Path file, boolean local) {
            super("Another chick-pkg operation is already in progress" + (local ? " in this JVM" : " (" + file + ")"));
            this.local = local;
        }
    }

    // Closing even an unlocked second descriptor can drop this process's POSIX record lock.
    private static final Set<Path> LOCKS = ConcurrentHashMap.newKeySet();

    public static Closeable acquireLock(Path lockFile, long maxWaitMs, long stepMs, BooleanSupplier cancelled)
            throws IOException {
        if (maxWaitMs < 0 || stepMs <= 0) throw new IllegalArgumentException("Invalid lock wait interval");
        Files.createDirectories(lockFile.toAbsolutePath().getParent());
        Path key = lockFile.toFile().getCanonicalFile().toPath();
        FileChannel channel = null;
        boolean reserved = false;
        long start = System.nanoTime();
        try {
            while (true) {
                if (Thread.currentThread().isInterrupted() || (cancelled != null && cancelled.getAsBoolean()))
                    throw new InterruptedIOException("Cancelled waiting for " + lockFile.getFileName());
                if (!reserved && LOCKS.add(key)) {
                    reserved = true;
                    channel = FileChannel.open(key, StandardOpenOption.CREATE, StandardOpenOption.WRITE);
                }
                boolean local = !reserved;
                if (reserved) {
                    try {
                        FileLock lock = channel.tryLock();
                        if (lock != null) {
                            FileChannel held = channel;
                            AtomicBoolean closed = new AtomicBoolean();
                            return () -> {
                                if (!closed.compareAndSet(false, true)) return;
                                try {
                                    try { lock.release(); } finally { held.close(); }
                                } finally {
                                    LOCKS.remove(key);
                                }
                            };
                        }
                    } catch (OverlappingFileLockException busy) {
                        local = true;
                    }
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
            try {
                if (channel != null) channel.close();
            } catch (IOException close) {
                failure.addSuppressed(close);
            } finally {
                if (reserved) LOCKS.remove(key);
            }
            throw failure;
        }
    }

    public static Closeable acquireDataLock(Path dataDir) throws IOException {
        return acquireDataLock(dataDir, DEFAULT_LOCK_WAIT_MS, null);
    }

    /** Ownership is tracked on the acquiring thread until the handle is closed. */
    public static Closeable acquireDataLock(Path dataDir, long maxWaitMs, BooleanSupplier cancelled) throws IOException {
        Closeable lock;
        try {
            lock = acquireLock(dataDir.resolve("chick-pkg.lock"), maxWaitMs, DEFAULT_LOCK_STEP_MS, cancelled);
        } catch (LockBusyException busy) {
            DebugLog.log("lock.contention", "kind=" + (busy.local ? "in_jvm" : "cross_proc") + " file=chick-pkg.lock");
            throw busy;
        }
        return track(L0_HELD, dataDir, lock);
    }

    // Canonical like the key in acquireLock, so aliases of one directory (links, letter case) share an entry.
    private static Path lockKey(Path path) throws IOException {
        return path.toFile().getCanonicalFile().toPath();
    }

    private static boolean holds(ThreadLocal<Set<Path>> held, Path path) throws IOException {
        var paths = held.get();
        return paths != null && paths.contains(lockKey(path));
    }

    private static boolean holdsAny(ThreadLocal<Set<Path>> held) {
        var paths = held.get();
        return paths != null && !paths.isEmpty();
    }

    /** LOCKS admits one holder per file, so a held key is never added twice. */
    private static Closeable track(ThreadLocal<Set<Path>> held, Path path, Closeable lock) throws IOException {
        Path key;
        try {
            key = lockKey(path);
        } catch (IOException | RuntimeException failure) {
            try {
                lock.close();
            } catch (IOException close) {
                failure.addSuppressed(close);
            }
            throw failure;
        }
        if (held.get() == null) held.set(ConcurrentHashMap.newKeySet());
        var paths = held.get();
        paths.add(key);
        return new Closeable() {
            private boolean closed;

            public synchronized void close() throws IOException {
                if (closed) return;
                closed = true;
                // Untrack first: once the OS lock is free, the same key may be taken again.
                paths.remove(key);
                if (held.get() == paths && paths.isEmpty()) held.remove();
                lock.close();
            }
        };
    }

    public static boolean holdsDataLock(Path dataDir) throws IOException {
        return holds(L0_HELD, dataDir);
    }

    public static boolean holdsWalLock(Path dataDir) throws IOException {
        return holds(WAL_HELD, dataDir);
    }

    public static Closeable acquireWalLock(Path dataDir) throws IOException {
        return acquireWalLock(dataDir, DEFAULT_LOCK_WAIT_MS, null);
    }

    /** Permanent L1 lock. Never unlink its file, even after releasing the OS lock. */
    public static Closeable acquireWalLock(Path dataDir, long maxWaitMs, BooleanSupplier cancelled) throws IOException {
        if (holdsAny(L0_HELD) || holdsAny(IPNS_HELD))
            throw new IllegalStateException("Lock hierarchy violation: cannot acquire WAL under data or IPNS lock");
        try {
            var file = dataDir.resolve("locks").resolve("wal.lock");
            return track(WAL_HELD, dataDir, acquireLock(file, maxWaitMs, DEFAULT_LOCK_STEP_MS, cancelled));
        } catch (LockBusyException busy) {
            DebugLog.log("lock.contention", "kind=" + (busy.local ? "in_jvm" : "cross_proc") + " file=locks/wal.lock");
            throw busy;
        }
    }

    public static Closeable acquireIpnsLock(Path dataDir, String ipnsId, BooleanSupplier cancelled) throws IOException {
        if (holdsAny(WAL_HELD))
            throw new IllegalStateException("Lock hierarchy violation: cannot acquire IPNS under WAL lock");
        if (holdsAny(L0_HELD))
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
        return track(IPNS_HELD, file, acquireLock(file, Long.MAX_VALUE / 2, 250L, cancelled));
    }
}
