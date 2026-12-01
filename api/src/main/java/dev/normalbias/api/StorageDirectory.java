package dev.normalbias.api;

import java.io.IOException;
import java.nio.file.*;

/** Canonical shared library root. Only individual operations take exclusive locks. */
public final class StorageDirectory implements AutoCloseable {
    private final Path root;
    public StorageDirectory(Path directory, boolean create) throws IOException {
        if (create) Files.createDirectories(directory);
        if (!Files.isDirectory(directory, LinkOption.NOFOLLOW_LINKS)) throw new IOException("Data directory must be an existing directory, not a symlink");
        root=directory.toRealPath();
    }
    public Path root() { return root; }
    LibraryLock coordinate() { return namedLock("library"); }
    LibraryLock namedLock(String name) { return new LibraryLock(root.resolve(".normal-bias-"+name+".lock")); }
    @Override public void close() { }
}
