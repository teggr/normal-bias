package dev.normalbias.api;

import jakarta.annotation.PostConstruct;
import jakarta.annotation.PreDestroy;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.boot.sql.init.dependency.DependsOnDatabaseInitialization;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

import java.io.IOException;
import java.io.InputStream;
import java.nio.channels.FileChannel;
import java.nio.file.*;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.*;
import java.util.concurrent.*;

/**
 * Remote-media workflow. The catalogue row is the only publication point. Object storage and SQLite cannot commit
 * together, so every change is a durable intent that is idempotently replayed or reconciled; nothing here is atomic
 * across the two systems.
 *
 * <p>Concurrency: operations on one content ID are mutually exclusive for their whole duration, including network calls,
 * through striped lock files in the shared data directory ({@link RemoteIdLocks}), so same-host processes sharing the directory
 * exclude each other as well as threads. The shared library lock is held only for short SQLite sections, never across a network call.
 */
@Service
@ConditionalOnProperty(name = "normalbias.storage.mode", havingValue = "b2")
@DependsOnDatabaseInitialization
public class RemoteCatalogue {
    private static final Logger LOG = LoggerFactory.getLogger(RemoteCatalogue.class);
    private final JdbcTemplate db;
    private final TransactionTemplate transaction;
    private final StorageDirectory directory;
    private final RemoteMedia media;
    private final Path staging, quarantine;
    private final RemoteIdLocks locks;
    private ScheduledExecutorService scheduler;
    @Value("${normalbias.storage.b2.recovery-initial-delay-ms:1000}") long recoveryInitialDelayMs = 1000;
    @Value("${normalbias.storage.b2.recovery-interval-ms:60000}") long recoveryIntervalMs = 60000;
    /** Failed recovery attempts back off exponentially from this base and the intent is marked FAILED after the maximum. */
    @Value("${normalbias.storage.b2.recovery-backoff-ms:60000}") long recoveryBackoffMs = 60000;
    @Value("${normalbias.storage.b2.recovery-max-attempts:8}") int recoveryMaxAttempts = 8;

    RemoteCatalogue(JdbcTemplate db, PlatformTransactionManager manager, StorageDirectory directory, RemoteMedia media) throws IOException {
        this.db = db;
        this.transaction = new TransactionTemplate(manager);
        this.directory = directory;
        this.media = media;
        this.locks = new RemoteIdLocks(directory.root());
        Path remote = directory.root().resolve("music/remote");
        if (Files.isSymbolicLink(remote)) throw new IOException("Storage directory must not be a symlink: " + remote);
        staging = Files.createDirectories(remote);
        quarantine = staging.resolve("quarantine");
        if (Files.isSymbolicLink(quarantine)) throw new IOException("Storage directory must not be a symlink: " + quarantine);
        Files.createDirectories(quarantine);
    }

    /** Recovery runs off the startup path so an unreachable bucket never delays or blocks the API. */
    @PostConstruct
    void start() {
        scheduler = Executors.newSingleThreadScheduledExecutor(task -> {
            var thread = new Thread(task, "remote-media-recovery");
            thread.setDaemon(true);
            return thread;
        });
        scheduler.scheduleWithFixedDelay(() -> {
            try { recover(); }
            catch (Exception | Error failure) { LOG.warn("Remote media recovery pass failed; it will be retried: {}", failure.toString()); }
        }, recoveryInitialDelayMs, recoveryIntervalMs, TimeUnit.MILLISECONDS);
    }

    @PreDestroy
    void stop() { if (scheduler != null) scheduler.shutdownNow(); }

    Path staging() { return staging; }
    private LibraryLock coordinate() { return directory.coordinate(); }

    private RemoteIdLocks.Handle acquire(String id) throws IOException {
        var handle = locks.tryAcquire(id);
        if (handle == null) throw TrackStore.error(HttpStatus.CONFLICT, "Another operation on this track is in progress; retry shortly");
        return handle;
    }

    private Optional<Track> find(String id) {
        try (var coordination = coordinate()) {
            return db.query("SELECT * FROM tracks WHERE id = ?", TrackStore.ROW, id).stream().findFirst();
        }
    }

    /**
     * Stores and publishes an upload. The staged file is removed here whenever no durable intent refers to it, so an early
     * remote failure or conflict cannot leak staging bytes; once an intent exists the bytes are kept for replay.
     */
    TrackStore.UploadResult upload(Track track, Path temp) throws IOException {
        String name = temp.getFileName().toString();
        if (!name.matches("upload-[0-9]+\\.part")) throw new IOException("Invalid upload staging name");
        boolean recorded = false;
        try {
            try (var guard = acquire(track.id())) {
                Optional<Track> existing = find(track.id());
                if (existing.isPresent()) {
                    // Duplicate of a published track: it is only listed after its object was verified, so nothing is re-sent unless the object is gone.
                    if (exists(existing.get())) return new TrackStore.UploadResult(existing.get(), false);
                    recorded = record(existing.get(), temp);
                    transfer(existing.get(), name);
                    return new TrackStore.UploadResult(existing.get(), false);
                }
                recorded = record(track, temp);
                transfer(track, name);
                return new TrackStore.UploadResult(track, true);
            }
        } finally {
            if (!recorded) Files.deleteIfExists(temp);
        }
    }

    /** Completes any recorded deletion, then writes the upload intent. Returns true once the staged bytes are referenced. */
    private boolean record(Track track, Path temp) throws IOException {
        String id = track.id(), name = temp.getFileName().toString();
        finishDeletion(id);
        try (var coordination = coordinate()) {
            var previous = db.query("SELECT staging_name, state, reason FROM remote_pending_uploads WHERE id = ?",
                    (r, n) -> new String[] {r.getString(1), r.getString(2), r.getString(3)}, id);
            if (!previous.isEmpty()) supersede(track, previous.getFirst());
            try (var file = FileChannel.open(temp, StandardOpenOption.WRITE)) { file.force(true); }
            db.update("INSERT INTO remote_pending_uploads (id, filename, title, artist, album, duration_ms, size_bytes, created_at, staging_name, state) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, 'PENDING')",
                    id, track.filename(), track.title(), track.artist(), track.album(), track.durationMs(), track.sizeBytes(), track.createdAt(), name);
        }
        return true;
    }

    /** A retry replaces an older intent. Failed or unverifiable bytes are quarantined as evidence, never deleted. */
    private void supersede(Track track, String[] previous) throws IOException {
        String oldName = previous[0];
        Path old = staging.resolve(oldName);
        boolean present = Files.isRegularFile(old, LinkOption.NOFOLLOW_LINKS);
        if (present && previous[1].equals("PENDING") && StorageOperations.matches(old, track)) {
            Files.delete(old); // redundant copy of the content being uploaded again
        } else {
            String kept = null;
            if (present) {
                kept = track.id() + "-" + System.currentTimeMillis() + ".part";
                Files.move(old, quarantine.resolve(kept), StandardCopyOption.ATOMIC_MOVE);
            }
            db.update("INSERT INTO remote_failed_uploads (id, reason, quarantined_name, recorded_at) VALUES (?, ?, ?, ?)",
                    track.id(), previous[2] != null ? previous[2] : "Superseded " + previous[1] + " upload", kept, java.time.Instant.now().toString());
            LOG.warn("Remote upload {} superseded by a retry; previous attempt kept as evidence ({}).", track.id(), kept);
        }
        db.update("DELETE FROM remote_pending_uploads WHERE id = ?", track.id());
    }

    /** Cheap presence check (size and signed hash metadata); it does not re-read the bytes. */
    boolean exists(Track track) throws IOException {
        var info = media.head(track.id());
        return info.isPresent() && verified(info.get(), track);
    }

    private static boolean verified(RemoteMedia.ObjectInfo info, Track track) {
        return info.size() == track.sizeBytes() && track.id().equals(info.sha256());
    }

    private void transfer(Track track, String name) throws IOException {
        Path temp = staging.resolve(name);
        if (!StorageOperations.matches(temp, track)) throw fail(track.id(), "Staged bytes are missing or do not match the content ID");
        media.put(track.id(), temp, track.sizeBytes());
        confirm(track, "after upload");
        publish(track, name);
    }

    /** Independent verification: metadata first, then the stored bytes are read back and hashed before anything is published. */
    private void confirm(Track track, String phase) throws IOException {
        String problem = check(track);
        if (problem != null) throw fail(track.id(), problem + " " + phase);
    }

    /** Returns null when the stored object verifies, else the reason it does not. Transport failures are thrown, not reported. */
    private String check(Track track) throws IOException {
        var info = media.head(track.id());
        if (info.isEmpty() || !verified(info.get(), track)) return "Remote object failed verification";
        long length = 0;
        String digest;
        try (InputStream input = media.read(track.id())) {
            var sha = sha256();
            byte[] buffer = new byte[65536];
            int count;
            while ((count = input.read(buffer)) != -1) { sha.update(buffer, 0, count); length += count; }
            digest = HexFormat.of().formatHex(sha.digest());
        }
        return length != track.sizeBytes() || !track.id().equals(digest) ? "Remote object bytes differ from the content ID" : null;
    }

    private IOException fail(String id, String reason) {
        db.update("UPDATE remote_pending_uploads SET state = 'FAILED', reason = ? WHERE id = ?", reason, id);
        LOG.error("Remote upload {} failed verification: {}. Nothing was published; staged bytes are kept as evidence.", id, reason);
        return new StorageOperations.UploadFailedException();
    }

    private void publish(Track track, String name) throws IOException {
        try (var coordination = coordinate()) {
            transaction.executeWithoutResult(status -> {
                if (db.queryForObject("SELECT COUNT(*) FROM tracks WHERE id = ?", Integer.class, track.id()) == 0) {
                    db.update("INSERT INTO tracks (id, filename, title, artist, album, duration_ms, size_bytes, created_at) VALUES (?, ?, ?, ?, ?, ?, ?, ?)",
                            track.id(), track.filename(), track.title(), track.artist(), track.album(), track.durationMs(), track.sizeBytes(), track.createdAt());
                }
                db.update("DELETE FROM remote_pending_uploads WHERE id = ?", track.id());
            });
            Files.deleteIfExists(staging.resolve(name));
        }
    }

    /**
     * Unpublishes first, then removes the object. Retrying a delete whose object removal failed (the row is already gone)
     * resumes it instead of answering 404, so the retained intent can be completed by the client as well as by recovery.
     */
    void delete(String id) throws IOException {
        try (var guard = acquire(id)) {
            try (var coordination = coordinate()) {
                var track = find(id);
                var intent = db.query("SELECT staging_name, state, reason FROM remote_pending_uploads WHERE id = ?",
                        (r, n) -> new String[] {r.getString(1), r.getString(2), r.getString(3)}, id);
                if (!intent.isEmpty()) {
                    // An unpublished upload is still recovering. For a published track the intent is only a repair attempt:
                    // deleting cancels it so it cannot republish later, and its bytes are kept as evidence if unverified.
                    if (track.isEmpty()) throw TrackStore.error(HttpStatus.CONFLICT, "An upload of this track is pending recovery");
                    supersede(track.get(), intent.getFirst());
                }
                boolean published = track.isPresent();
                boolean pending = db.queryForObject("SELECT COUNT(*) FROM remote_pending_deletions WHERE id = ?", Integer.class, id) != 0;
                if (!published && !pending) throw TrackStore.error(HttpStatus.NOT_FOUND, "Track not found");
                if (published) transaction.executeWithoutResult(status -> {
                    db.update("INSERT OR IGNORE INTO remote_pending_deletions VALUES (?)", id);
                    db.update("DELETE FROM tracks WHERE id = ?", id);
                });
            }
            finishDeletion(id);
        }
    }

    /**
     * Removes the object and confirms it is no longer served. B2 versions every file, so a DELETE without a version ID only
     * hides the name: older versions remain stored (and readable by version ID to a key that may do so) until a lifecycle
     * rule or versioned delete removes them. This proves logical deletion only; physical removal is not managed here.
     */
    private void finishDeletion(String id) throws IOException {
        try (var coordination = coordinate()) {
            if (db.queryForObject("SELECT COUNT(*) FROM remote_pending_deletions WHERE id = ?", Integer.class, id) == 0) return;
            if (db.queryForObject("SELECT COUNT(*) FROM tracks WHERE id = ?", Integer.class, id) != 0)
                throw new IOException("Conflicting deletion intent; preserving remote audio for " + id);
        }
        media.delete(id);
        if (media.head(id).isPresent())
            throw new RemoteMedia.RemoteMediaException("Remote object is still served after deletion; the deletion stays pending", 502);
        db.update("DELETE FROM remote_pending_deletions WHERE id = ?", id);
    }

    private record Pending(Track track, String name, int attempts) {}

    /**
     * Replays durable intents. Unreachable storage leaves them in place; it never discards evidence. Safe to run repeatedly.
     * Each item is isolated: one failing or slow upload cannot stop the others, failed uploads back off exponentially, and an
     * upload that keeps failing is marked FAILED (bytes kept) instead of being re-sent forever.
     */
    void recover() throws IOException {
        for (String id : db.queryForList("SELECT id FROM remote_pending_deletions ORDER BY id", String.class)) {
            try (var guard = locks.tryAcquire(id)) {
                if (guard == null) continue; // another thread or process is working on this track
                finishDeletion(id);
            } catch (IOException | RuntimeException failure) { LOG.warn("Remote deletion {} still pending: {}", id, failure.getMessage()); }
        }
        var uploads = db.query("SELECT *, 'embedded' AS artwork_revision FROM remote_pending_uploads WHERE state = 'PENDING' AND next_attempt_ms <= ? ORDER BY next_attempt_ms, id",
                (r, n) -> new Pending(TrackStore.ROW.mapRow(r, n), r.getString("staging_name"), r.getInt("attempts")), System.currentTimeMillis());
        for (var upload : uploads) {
            String id = upload.track().id();
            try (var guard = locks.tryAcquire(id)) {
                if (guard == null) continue;
                // The intent may have been completed or cancelled while this pass was queued.
                if (db.queryForObject("SELECT COUNT(*) FROM remote_pending_uploads WHERE id = ? AND state = 'PENDING'", Integer.class, id) != 0)
                    resume(upload.track(), upload.name(), upload.attempts());
            } catch (IOException | RuntimeException failure) { LOG.warn("Remote upload {} could not be recovered this pass: {}", id, failure.getMessage()); }
        }
        try (var coordination = coordinate()) {
            var referenced = new HashSet<>(db.queryForList("SELECT staging_name FROM remote_pending_uploads", String.class));
            try (var files = Files.list(staging)) {
                for (Path file : files.toList()) {
                    String name = file.getFileName().toString();
                    if (!referenced.contains(name) && !StorageOperations.active(file)
                            && name.matches("upload-[0-9]+\\.part") && Files.isRegularFile(file, LinkOption.NOFOLLOW_LINKS)) Files.delete(file);
                }
            }
        }
    }

    private void resume(Track track, String name, int attempts) throws IOException {
        try {
            Path temp = staging.resolve(name);
            boolean staged = Files.exists(temp, LinkOption.NOFOLLOW_LINKS);
            if (staged && !StorageOperations.matches(temp, track)) { fail(track.id(), "Staged bytes do not match the content ID"); return; }
            // An object that already verifies (for example a PUT that landed before the earlier attempt failed) is not sent again.
            String problem = check(track);
            if (problem != null) {
                if (!staged) { fail(track.id(), "Staged bytes are missing and no verified remote object exists"); return; }
                media.put(track.id(), temp, track.sizeBytes());
                problem = check(track);
                if (problem != null) { fail(track.id(), "Remote object failed verification during recovery: " + problem); return; }
            }
            publish(track, name);
        } catch (IOException | RuntimeException failure) {
            noteFailedAttempt(track.id(), attempts, failure);
            throw failure;
        }
    }

    private void noteFailedAttempt(String id, int attempts, Exception failure) {
        int made = attempts + 1;
        if (made >= recoveryMaxAttempts) {
            db.update("UPDATE remote_pending_uploads SET state = 'FAILED', attempts = ?, reason = ? WHERE id = ?", made,
                    "Gave up after " + made + " failed recovery attempts (last: " + failure.getMessage() + "); staged bytes kept. Upload again to retry.", id);
            LOG.error("Remote upload {} gave up after {} failed recovery attempts; staged bytes are kept as evidence.", id, made);
        } else {
            long delay = Math.min(recoveryBackoffMs << Math.min(made - 1, 10), 3_600_000L);
            db.update("UPDATE remote_pending_uploads SET attempts = ?, next_attempt_ms = ? WHERE id = ?", made, System.currentTimeMillis() + delay, id);
        }
    }

    /** Report-only comparison of the catalogue, recovery intents and the bucket. Objects are never deleted automatically. */
    void reconcile(boolean full, StorageInspector.Observer observer) throws IOException {
        var tracks = db.query("SELECT * FROM tracks ORDER BY id", TrackStore.ROW);
        observer.snapshot(tracks.size());
        var objects = new HashMap<String, RemoteMedia.ObjectInfo>();
        for (var object : media.list()) {
            if (object.id() == null) observer.finding(new StorageInspector.Finding("UNEXPECTED_OBJECT", object.key(), "", "Not a content-addressed audio object"));
            else objects.put(object.id(), object);
        }
        for (Track track : tracks) {
            var object = objects.remove(track.id());
            if (object == null) observer.finding(new StorageInspector.Finding("MISSING_OBJECT", track.id(), track.id(), "Catalogue audio is absent from the bucket"));
            else if (object.size() != track.sizeBytes()) observer.finding(new StorageInspector.Finding("SIZE_MISMATCH", object.key(), track.id(), "Object size differs from catalogue"));
            else if (full) {
                try (InputStream input = media.read(track.id())) {
                    if (!track.id().equals(hash(input))) observer.finding(new StorageInspector.Finding("HASH_MISMATCH", object.key(), track.id(), "SHA-256 differs from content ID"));
                } catch (IOException failure) {
                    observer.finding(new StorageInspector.Finding("UNREADABLE", object.key(), track.id(), failure.getMessage()));
                }
            }
            observer.visited(false);
        }
        var pending = new HashSet<String>();
        db.query("SELECT id, state, reason FROM remote_pending_uploads ORDER BY id", rows -> {
            pending.add(rows.getString(1));
            observer.finding(new StorageInspector.Finding(rows.getString(2).equals("FAILED") ? "FAILED_UPLOAD" : "PENDING_UPLOAD",
                    "music/remote", rows.getString(1), rows.getString(3) == null ? "Pending; background recovery retries it" : rows.getString(3)));
        });
        for (String id : db.queryForList("SELECT id FROM remote_pending_deletions ORDER BY id", String.class)) {
            pending.add(id);
            observer.finding(new StorageInspector.Finding("PENDING_DELETION", id, id, "Object deletion not yet confirmed; background recovery or a repeated delete retries it"));
        }
        db.query("SELECT id, reason, quarantined_name FROM remote_failed_uploads ORDER BY seq", rows -> {
            observer.finding(new StorageInspector.Finding("FAILED_UPLOAD_EVIDENCE", rows.getString(3) == null ? "music/remote/quarantine" : "music/remote/quarantine/" + rows.getString(3),
                    rows.getString(1), "Kept after a retry superseded a failed upload: " + rows.getString(2)));
        });
        objects.values().stream().sorted(Comparator.comparing(RemoteMedia.ObjectInfo::key)).forEach(object -> {
            if (!pending.contains(object.id())) observer.finding(new StorageInspector.Finding("ORPHAN_OBJECT", object.key(), object.id(), "Object has no catalogue row or recovery intent; not deleted"));
        });
    }

    private static MessageDigest sha256() {
        try { return MessageDigest.getInstance("SHA-256"); }
        catch (NoSuchAlgorithmException e) { throw new IllegalStateException(e); }
    }

    private static String hash(InputStream input) throws IOException {
        var digest = sha256();
        byte[] buffer = new byte[65536];
        int count;
        while ((count = input.read(buffer)) != -1) digest.update(buffer, 0, count);
        return HexFormat.of().formatHex(digest.digest());
    }

    RemoteMedia media() { return media; }
}
