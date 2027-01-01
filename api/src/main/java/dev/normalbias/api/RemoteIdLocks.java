package dev.normalbias.api;

import java.io.IOException;
import java.nio.channels.FileChannel;
import java.nio.channels.FileLock;
import java.nio.channels.OverlappingFileLockException;
import java.nio.file.*;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.locks.ReentrantLock;

/**
 * Non-blocking per-track exclusion for remote operations. A content ID maps to one of a fixed number of stripe lock files in
 * the shared data directory, so processes on the same host (for example overlapping deploy4j containers on one bind mount)
 * exclude each other; the OS releases the lock if a process dies. Unrelated IDs sharing a stripe can see a spurious
 * "busy" and must retry. Lock files are never removed. This only works on a local filesystem; it gives no protection across hosts.
 */
final class RemoteIdLocks {
    static final int STRIPES = 64;
    private static final ConcurrentHashMap<Path, ReentrantLock[]> IN_PROCESS = new ConcurrentHashMap<>();
    private final Path root;
    private final ReentrantLock[] local;

    RemoteIdLocks(Path root) {
        this.root = root.toAbsolutePath().normalize();
        local = IN_PROCESS.computeIfAbsent(this.root, ignored -> {
            var locks = new ReentrantLock[STRIPES];
            for (int i = 0; i < STRIPES; i++) locks[i] = new ReentrantLock();
            return locks;
        });
    }

    static int stripe(String id) {
        StorageOperations.requireId(id);
        return (int) (Long.parseLong(id.substring(0, 8), 16) % STRIPES);
    }

    /** Returns null if another thread or process holds the track's stripe. */
    Handle tryAcquire(String id) throws IOException {
        int stripe = stripe(id);
        var mutex = local[stripe];
        if (!mutex.tryLock()) return null;
        FileChannel channel = null;
        try {
            Path file = root.resolve(String.format(".normal-bias-remote-op-%02d.lock", stripe));
            if (Files.isSymbolicLink(file)) throw new IOException("Lock must not be a symlink");
            channel = FileChannel.open(file, StandardOpenOption.CREATE, StandardOpenOption.WRITE);
            FileLock lock;
            try { lock = channel.tryLock(); }
            catch (OverlappingFileLockException sameProcess) { lock = null; }
            if (lock == null) { channel.close(); mutex.unlock(); return null; }
            return new Handle(mutex, channel, lock);
        } catch (IOException | RuntimeException failure) {
            try { if (channel != null) channel.close(); } catch (IOException suppressed) { failure.addSuppressed(suppressed); }
            mutex.unlock();
            throw failure;
        }
    }

    static final class Handle implements AutoCloseable {
        private final ReentrantLock mutex;
        private final FileChannel channel;
        private final FileLock lock;
        private Handle(ReentrantLock mutex, FileChannel channel, FileLock lock) { this.mutex = mutex; this.channel = channel; this.lock = lock; }
        @Override public void close() {
            try { lock.release(); channel.close(); }
            catch (IOException failure) { throw new java.io.UncheckedIOException(failure); }
            finally { mutex.unlock(); }
        }
    }
}
