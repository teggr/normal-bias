package dev.normalbias.api;

import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.json.JsonMapper;
import java.io.*;
import java.nio.channels.*;
import java.nio.file.*;

/** Small shared job snapshots; atomic replacement prevents readers seeing partial JSON. */
final class SharedJobs {
    static final ObjectMapper JSON = JsonMapper.builder().findAndAddModules().build();
    static void write(Path path, Object value) {
        try {
            Files.createDirectories(path.getParent());
            Path temp = Files.createTempFile(path.getParent(), "snapshot-", ".tmp");
            try {
                Files.write(temp, JSON.writeValueAsBytes(value));
                Files.move(temp, path, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
            } finally { Files.deleteIfExists(temp); }
        } catch (IOException failure) { throw new UncheckedIOException(failure); }
    }
    static <T> T read(Path path, Class<T> type) {
        try { return JSON.readValue(Files.readAllBytes(path), type); }
        catch (IOException failure) { throw new UncheckedIOException(failure); }
        catch (tools.jackson.core.JacksonException failure) { throw new UncheckedIOException(new IOException(failure)); }
    }
    private static final java.util.Set<Path> LOCAL = new java.util.HashSet<>();
    static final class Lease implements AutoCloseable {
        private final Path path;
        private final FileChannel channel;
        private boolean closed;
        Lease(Path path, FileChannel channel) { this.path=path;this.channel=channel; }
        public void close() throws IOException {
            synchronized (LOCAL) { if (!closed) { closed=true; try { channel.close(); } finally { LOCAL.remove(path); } } }
        }
    }
    static Lease claim(Path path) throws IOException {
        path = path.toAbsolutePath().normalize();
        synchronized (LOCAL) {
        if (LOCAL.contains(path)) return null;
        Files.createDirectories(path.getParent());
        if (Files.isSymbolicLink(path)) throw new IOException("Job lock must not be a symlink");
        FileChannel channel = FileChannel.open(path, StandardOpenOption.CREATE, StandardOpenOption.WRITE);
        try {
            if (channel.tryLock() != null) { LOCAL.add(path); return new Lease(path,channel); }
        } catch (OverlappingFileLockException busy) { }
        channel.close();
        return null;
        }
    }
}
