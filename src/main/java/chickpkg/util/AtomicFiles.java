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
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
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
    private static final ThreadLocal<Integer> L0_HELD = ThreadLocal.withInitial(() -> 0);
    private static final Set<Path> IN_JVM_LOCKS = ConcurrentHashMap.newKeySet();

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

    public static Closeable acquireLock(Path lockFile, long maxWaitMs, long stepMs, BooleanSupplier cancelled)
            throws IOException {
        if (maxWaitMs < 0 || stepMs <= 0) throw new IllegalArgumentException("Invalid lock wait interval");
        Path normLock = lockFile.toAbsolutePath().normalize();
        Files.createDirectories(normLock.getParent());
        long start = System.nanoTime();
        while (!IN_JVM_LOCKS.add(normLock)) {
            if (Thread.currentThread().isInterrupted() || (cancelled != null && cancelled.getAsBoolean()))
                throw new InterruptedIOException("Cancelled waiting for " + normLock.getFileName());
            long remaining = maxWaitMs - TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - start);
            if (remaining <= 0) throw new LockBusyException(lockFile, true);
            try {
                Thread.sleep(Math.min(stepMs, remaining));
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                throw new InterruptedIOException("Interrupted waiting for " + normLock.getFileName());
            }
        }
        FileChannel channel = null;
        try {
            channel = FileChannel.open(normLock, StandardOpenOption.CREATE, StandardOpenOption.WRITE);
            while (true) {
                if (Thread.currentThread().isInterrupted() || (cancelled != null && cancelled.getAsBoolean()))
                    throw new InterruptedIOException("Cancelled waiting for " + normLock.getFileName());
                boolean local = false;
                try {
                    FileLock lock = channel.tryLock();
                    if (lock != null) {
                        final FileChannel ch = channel;
                        return new Closeable() {
                            private boolean closed;

                            @Override
                            public synchronized void close() throws IOException {
                                if (closed) return;
                                closed = true;
                                try {
                                    try { lock.release(); } finally { ch.close(); }
                                } finally {
                                    IN_JVM_LOCKS.remove(normLock);
                                }
                            }
                        };
                    }
                } catch (OverlappingFileLockException busy) {
                    local = true;
                }
                long remaining = maxWaitMs - TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - start);
                if (remaining <= 0) throw new LockBusyException(lockFile, local);
                try {
                    Thread.sleep(Math.min(stepMs, remaining));
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    throw new InterruptedIOException("Interrupted waiting for " + normLock.getFileName());
                }
            }
        } catch (IOException | RuntimeException | Error failure) {
            if (channel != null) {
                try { channel.close(); } catch (IOException close) { failure.addSuppressed(close); }
            }
            IN_JVM_LOCKS.remove(normLock);
            throw failure;
        }
    }

    public static Closeable acquireDataLock(Path dataDir) throws IOException {
        return acquireDataLock(dataDir, DEFAULT_LOCK_WAIT_MS, null);
    }

    /** L0 must be closed on the acquiring thread. */
    public static Closeable acquireDataLock(Path dataDir, long maxWaitMs, BooleanSupplier cancelled) throws IOException {
        Closeable lock;
        try {
            lock = acquireLock(dataDir.resolve("chick-pkg.lock"), maxWaitMs, DEFAULT_LOCK_STEP_MS, cancelled);
        } catch (LockBusyException busy) {
            DebugLog.log("lock.contention", "kind=" + (busy.local ? "in_jvm" : "cross_proc") + " file=chick-pkg.lock");
            throw busy;
        }
        L0_HELD.set(L0_HELD.get() + 1);
        return new Closeable() {
            private boolean closed;

            public void close() throws IOException {
                if (closed) return;
                closed = true;
                try {
                    lock.close();
                } finally {
                    int depth = L0_HELD.get() - 1;
                    if (depth == 0) L0_HELD.remove();
                    else L0_HELD.set(depth);
                }
            }
        };
    }

    public static Closeable acquireIpnsLock(Path dataDir, String ipnsId, BooleanSupplier cancelled) throws IOException {
        if (L0_HELD.get() > 0)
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
}
