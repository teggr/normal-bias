package dev.normalbias.api;

import java.nio.file.Path;

/** Test helper run in a separate JVM: holds the production per-track lock until its stdin closes. */
public final class RemoteIdLockHolder {
    public static void main(String[] args) throws Exception {
        try (var handle = new RemoteIdLocks(Path.of(args[0]).toRealPath()).tryAcquire(args[1])) {
            if (handle == null) { System.out.println("BUSY"); return; }
            System.out.println("LOCKED");
            System.out.flush();
            System.in.read();
        }
    }
}
