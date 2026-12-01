package dev.normalbias.api;

import java.io.*;
import java.nio.channels.*;
import java.nio.file.*;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.locks.ReentrantLock;

/** Same-host coordination, released by the OS after a process crash. Never unlink lock files. */
final class LibraryLock implements AutoCloseable {
    private static final ConcurrentHashMap<Path, Entry> ENTRIES = new ConcurrentHashMap<>();
    private static final class Entry {
        final ReentrantLock mutex = new ReentrantLock(true);
        FileChannel channel;
        FileLock file;
    }
    private final Entry entry;
    LibraryLock(Path path) {
        entry = ENTRIES.computeIfAbsent(path.toAbsolutePath().normalize(), ignored -> new Entry());
        entry.mutex.lock();
        if (entry.mutex.getHoldCount() == 1) {
            try {
                if (Files.isSymbolicLink(path)) throw new IOException("Lock must not be a symlink");
                entry.channel = FileChannel.open(path, StandardOpenOption.CREATE, StandardOpenOption.WRITE);
                entry.file = entry.channel.lock();
            } catch (IOException | RuntimeException failure) {
                try { if (entry.channel != null) entry.channel.close(); } catch (IOException suppressed) { failure.addSuppressed(suppressed); }
                entry.mutex.unlock();
                if (failure instanceof IOException io) throw new UncheckedIOException(io);
                throw (RuntimeException) failure;
            }
        }
    }
    @Override public void close() {
        try {
            if (entry.mutex.getHoldCount() == 1) {
                try { entry.file.release(); } finally { entry.channel.close(); }
            }
        } catch (IOException failure) { throw new UncheckedIOException(failure); }
        finally { entry.mutex.unlock(); }
    }
}
