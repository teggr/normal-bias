package dev.normalbias.api;

import java.io.IOException;
import java.io.InputStream;
import java.nio.file.Path;
import java.util.List;
import java.util.Optional;

/** Minimal object-store contract for audio, addressed by content ID (SHA-256). Implementations hold no catalogue state. */
interface RemoteMedia {
    record ObjectInfo(String key, String id, long size, String sha256) {}

    /** Uploads the file with its content hash bound to the request and recorded as object metadata. */
    void put(String id, Path file, long size) throws IOException;
    Optional<ObjectInfo> head(String id) throws IOException;
    /** Returns exactly the inclusive byte range; fails if the store answers anything else. */
    InputStream range(String id, long start, long end, long expectedSize) throws IOException;
    InputStream read(String id) throws IOException;
    /** Idempotent: deleting an absent object succeeds. */
    void delete(String id) throws IOException;
    List<ObjectInfo> list() throws IOException;

    final class RemoteMediaException extends IOException {
        private final int status;
        RemoteMediaException(String message, int status) { super(message); this.status = status; }
        RemoteMediaException(String message, Throwable cause) { super(message, cause); status = -1; }
        int status() { return status; }
    }
}
