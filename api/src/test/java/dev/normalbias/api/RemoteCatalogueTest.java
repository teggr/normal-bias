package dev.normalbias.api;

import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.*;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.beans.factory.support.StaticListableBeanFactory;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.web.server.ResponseStatusException;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.*;

import static org.junit.jupiter.api.Assertions.*;

/** Interrupted writes/deletes and reconciliation for the remote backend. No claim of DB/object-store atomicity is tested or made. */
class RemoteCatalogueTest {
    @TempDir Path root;
    FakeS3 s3;
    byte[] tone;
    String id;

    @BeforeEach void start() throws Exception {
        s3 = new FakeS3();
        try (var input = getClass().getResourceAsStream("/tone.mp3")) { tone = input.readAllBytes(); }
        id = FakeS3.sha(tone);
    }
    @AfterEach void stop() { s3.close(); }

    final class Instance implements AutoCloseable {
        final StorageDirectory directory;
        final SqliteDataSource source;
        final JdbcTemplate db;
        final RemoteCatalogue remote;
        final TrackStore store;
        Instance() throws Exception { this(true); }
        Instance(boolean recoverAtStart) throws Exception {
            directory = new StorageDirectory(root, true);
            source = new SqliteDataSource("jdbc:sqlite:" + root.resolve("catalogue.sqlite"));
            SchemaMigrations.migrate(Flyway.configure().dataSource(source).locations("classpath:db/sqlite").cleanDisabled(true).load());
            db = new JdbcTemplate(source);
            var manager = new DataSourceTransactionManager(source);
            var operations = new StorageOperations(db, manager, directory);
            remote = new RemoteCatalogue(db, manager, directory, s3.client());
            if (recoverAtStart) remote.recover(); // what the first scheduled pass does; construction itself touches no network
            var beans = new StaticListableBeanFactory();
            beans.addBean("remote", remote);
            store = new TrackStore(db, operations, 1048576, beans.getBeanProvider(RemoteCatalogue.class));
        }
        TrackStore.UploadResult upload() throws IOException { return store.upload(new ByteArrayInputStream(tone), "tone.mp3", tone.length); }
        int count(String table) { return db.queryForObject("SELECT COUNT(*) FROM " + table, Integer.class); }
        List<String> staged() throws IOException { try (var files = Files.list(root.resolve("music/remote"))) { return files.filter(Files::isRegularFile).map(p -> p.getFileName().toString()).sorted().toList(); } }
        @Override public void close() { directory.close(); }
    }

    record Findings(List<StorageInspector.Finding> all) implements StorageInspector.Observer {
        Findings() { this(new ArrayList<>()); }
        public void snapshot(long tracks) { }
        public void visited(boolean changed) { }
        public void finding(StorageInspector.Finding finding) { all.add(finding); }
        Set<String> kinds() { return new TreeSet<>(all.stream().map(StorageInspector.Finding::kind).toList()); }
    }

    @Test void uploadPublishesOnlyAfterTheObjectIsVerifiedAndLeavesNoRecoveryState() throws Exception {
        try (var i = new Instance()) {
            s3.beforePut = key -> { // while the transfer is in flight: nothing published, intent recorded
                assertEquals(0, i.count("tracks"));
                assertEquals(1, i.count("remote_pending_uploads"));
            };
            var result = i.upload();
            assertTrue(result.created());
            assertEquals(id, result.track().id());
            assertEquals(1, i.count("tracks"));
            assertEquals(0, i.count("remote_pending_uploads"));
            assertEquals(List.of(), i.staged());
            assertArrayEquals(tone, s3.objects.get(FakeS3.key(id)).body());
            assertEquals(0, Files.list(root.resolve("music")).filter(p -> p.toString().endsWith(".mp3")).count()); // no local audio copy
            long puts = s3.count("PUT");
            assertFalse(i.upload().created()); // duplicate: verified remotely, no second transfer
            assertEquals(puts, s3.count("PUT"));
            assertTrue(i.store.uploadPresent(id));
        }
    }

    @Test void remoteVerificationFailureNeverPublishesAndAHealthyRetryClearsTheFailure() throws Exception {
        try (var i = new Instance()) {
            s3.corruptPuts = true;
            assertThrows(StorageOperations.UploadFailedException.class, i::upload);
            assertEquals(0, i.count("tracks"));
            assertEquals("FAILED", i.db.queryForObject("SELECT state FROM remote_pending_uploads", String.class));
            assertEquals(0, i.store.list(0, 50, "").total());
            assertFalse(i.store.uploadPresent(id)); // corrupt object is not treated as present
            s3.corruptPuts = false;
            assertTrue(i.upload().created());
            assertEquals(1, i.count("tracks"));
            assertEquals(0, i.count("remote_pending_uploads"));
            assertEquals(List.of(), i.staged());
        }
    }

    @Test void interruptedTransferKeepsIntentAndBytesThenRetryOrRestartCompletesIdempotently() throws Exception {
        try (var i = new Instance()) {
            s3.fail("PUT", 1);
            assertThrows(RemoteMedia.RemoteMediaException.class, i::upload);
            assertEquals(0, i.count("tracks"));
            assertEquals(1, i.count("remote_pending_uploads"));
            assertEquals(1, i.staged().size());
            assertThrows(ResponseStatusException.class, () -> i.store.get(id));
        }
        try (var i = new Instance()) { // restart replays the intent
            assertEquals(1, i.count("tracks"));
            assertEquals(0, i.count("remote_pending_uploads"));
            assertEquals(List.of(), i.staged());
            assertEquals(1, s3.objects.size());
            i.remote.recover(); // replay is idempotent
            assertEquals(1, i.count("tracks"));
        }
    }

    @Test void failureAfterTheObjectLandedIsRecoveredWithoutDuplicatesOrEarlyPublication() throws Exception {
        try (var i = new Instance()) {
            s3.fail("HEAD", 1); // verification cannot complete although the PUT succeeded
            assertThrows(RemoteMedia.RemoteMediaException.class, i::upload);
            assertEquals(0, i.count("tracks"));
            assertEquals(1, s3.objects.size());
        }
        try (var i = new Instance()) {
            assertEquals(1, i.count("tracks"));
            assertEquals(1, s3.objects.size());
        }
    }

    @Test void retryingTheSameUploadAdoptsThePendingIntent() throws Exception {
        try (var i = new Instance()) {
            s3.fail("PUT", 1);
            assertThrows(RemoteMedia.RemoteMediaException.class, i::upload);
            assertTrue(i.upload().created());
            assertEquals(1, i.count("tracks"));
            assertEquals(0, i.count("remote_pending_uploads"));
            assertEquals(List.of(), i.staged());
        }
    }

    @Test void lostStagedBytesPublishOnlyAVerifiedObjectOtherwiseRecordFailure() throws Exception {
        try (var i = new Instance()) {
            s3.fail("HEAD", 1);
            assertThrows(RemoteMedia.RemoteMediaException.class, i::upload);
            for (String name : i.staged()) Files.delete(root.resolve("music/remote").resolve(name));
        }
        try (var i = new Instance()) { assertEquals(1, i.count("tracks")); } // object verified by size and signed content hash
        s3.objects.clear();
        try (var i = new Instance()) { i.db.update("DELETE FROM tracks"); }
        try (var i = new Instance()) {
            s3.fail("PUT", 1);
            assertThrows(RemoteMedia.RemoteMediaException.class, i::upload);
            for (String name : i.staged()) Files.delete(root.resolve("music/remote").resolve(name));
        }
        try (var i = new Instance()) { // nothing to publish: intent marked failed, catalogue unchanged
            assertEquals(0, i.count("tracks"));
            assertEquals("FAILED", i.db.queryForObject("SELECT state FROM remote_pending_uploads", String.class));
        }
    }

    @Test void deleteUnpublishesFirstAndAFailedObjectDeleteIsRetainedAndRetried() throws Exception {
        try (var i = new Instance()) {
            i.upload();
            s3.fail("DELETE", 1);
            assertThrows(RemoteMedia.RemoteMediaException.class, () -> i.store.delete(id));
            assertEquals(0, i.count("tracks")); // already unpublished: cannot be played or listed
            assertThrows(ResponseStatusException.class, () -> i.store.get(id));
            assertEquals(1, i.count("remote_pending_deletions"));
            assertTrue(s3.objects.containsKey(FakeS3.key(id))); // object still exists until deletion is confirmed
        }
        try (var i = new Instance()) {
            assertEquals(0, i.count("remote_pending_deletions"));
            assertFalse(s3.objects.containsKey(FakeS3.key(id)));
            i.remote.recover(); // deleting an absent object stays a no-op
        }
    }

    @Test void reuploadAfterAnIncompleteDeleteRetriesTheDeleteFirstAndRefusesToPublishWhileItFails() throws Exception {
        try (var i = new Instance()) {
            i.upload();
            s3.fail("DELETE", 2);
            assertThrows(RemoteMedia.RemoteMediaException.class, () -> i.store.delete(id));
            assertThrows(RemoteMedia.RemoteMediaException.class, i::upload); // delete still failing: no publication
            assertEquals(0, i.count("tracks"));
            assertTrue(i.upload().created()); // delete now succeeds, then the new copy is stored
            assertEquals(1, i.count("tracks"));
            assertTrue(s3.objects.containsKey(FakeS3.key(id)));
            assertEquals(0, i.count("remote_pending_deletions"));
        }
    }

    @Test void deleteCancelsAStalePendingRepairUploadSoRecoveryCannotRepublishIt() throws Exception {
        try (var i = new Instance()) {
            i.upload();
            i.db.update("INSERT INTO remote_pending_uploads (id, filename, title, duration_ms, size_bytes, created_at, staging_name, state) VALUES (?, 'x.mp3', 'x', 1, ?, CURRENT_TIMESTAMP, 'upload-1.part', 'PENDING')", id, tone.length);
            i.store.delete(id);
            assertEquals(0, i.count("tracks"));
            assertEquals(0, i.count("remote_pending_uploads"));
            i.remote.recover();
            assertEquals(0, i.count("tracks"));
            assertTrue(s3.objects.isEmpty());
        }
    }

    @Test void aFailedRepairUploadDoesNotBlockDeletingTheExistingTrackAndItsEvidenceIsKept() throws Exception {
        try (var i = new Instance()) {
            i.upload();
            s3.objects.clear(); // published track whose object is gone: re-uploading the same content is a repair
            s3.flipPuts = true;
            assertThrows(StorageOperations.UploadFailedException.class, i::upload);
            assertEquals(1, i.count("tracks"));
            assertEquals("FAILED", i.db.queryForObject("SELECT state FROM remote_pending_uploads", String.class));
            s3.flipPuts = false;
            i.store.delete(id); // used to answer 409 indefinitely
            assertEquals(0, i.count("tracks"));
            assertEquals(0, i.count("remote_pending_uploads"));
            assertEquals(0, i.count("remote_pending_deletions"));
            assertEquals(1, i.count("remote_failed_uploads"));
            String kept = i.db.queryForObject("SELECT quarantined_name FROM remote_failed_uploads", String.class);
            assertTrue(Files.exists(root.resolve("music/remote/quarantine").resolve(kept)));
            assertTrue(s3.objects.isEmpty());
        }
    }

    @Test void anUnpublishedPendingUploadStillRefusesDeletion() throws Exception {
        try (var i = new Instance()) {
            s3.fail("PUT", 1);
            assertThrows(RemoteMedia.RemoteMediaException.class, i::upload);
            assertEquals(409, assertThrows(ResponseStatusException.class, () -> i.store.delete(id)).getStatusCode().value());
            assertEquals(1, i.count("remote_pending_uploads"));
        }
    }

    @Test void reconciliationReportsDriftWithoutDeletingAnything() throws Exception {
        try (var i = new Instance()) {
            i.upload();
            var quick = new Findings();
            i.remote.reconcile(true, quick);
            assertEquals(Set.of(), quick.kinds());

            s3.objects.put(FakeS3.key("b".repeat(64)), new FakeS3.Object(new byte[3], null)); // orphan
            s3.objects.put("audio/readme.txt", new FakeS3.Object(new byte[1], null));
            s3.objects.put(FakeS3.key(id), new FakeS3.Object(Arrays.copyOf(tone, tone.length - 1), id)); // truncated
            s3.pageSize = 1;
            var report = new Findings();
            i.remote.reconcile(false, report);
            assertEquals(Set.of("ORPHAN_OBJECT", "SIZE_MISMATCH", "UNEXPECTED_OBJECT"), report.kinds());

            byte[] flipped = tone.clone(); flipped[100] ^= 1; // same size, different content
            s3.objects.put(FakeS3.key(id), new FakeS3.Object(flipped, id));
            var shallow = new Findings(); i.remote.reconcile(false, shallow);
            assertFalse(shallow.kinds().contains("HASH_MISMATCH")); // quick mode trusts size only
            var deep = new Findings(); i.remote.reconcile(true, deep);
            assertTrue(deep.kinds().contains("HASH_MISMATCH"));

            s3.objects.remove(FakeS3.key(id));
            var missing = new Findings(); i.remote.reconcile(false, missing);
            assertTrue(missing.kinds().contains("MISSING_OBJECT"));
            assertEquals(2, s3.objects.size()); // report-only
            assertEquals(1, i.count("tracks"));
        }
    }

    @Test void reconciliationListsPendingAndFailedIntents() throws Exception {
        try (var i = new Instance()) {
            s3.corruptPuts = true;
            assertThrows(StorageOperations.UploadFailedException.class, i::upload);
            var report = new Findings(); i.remote.reconcile(false, report);
            assertTrue(report.kinds().contains("FAILED_UPLOAD"));
            assertEquals(Set.of("FAILED_UPLOAD"), report.kinds()); // the object is accounted for by the intent, not reported as an orphan
        }
    }

    @Test void constructingTheCatalogueDoesNoNetworkWorkSoAnUnreachableBucketCannotBlockStartup() throws Exception {
        try (var i = new Instance()) { s3.fail("DELETE", 1); i.upload(); assertThrows(RemoteMedia.RemoteMediaException.class, () -> i.store.delete(id)); }
        s3.calls.clear();
        try (var i = new Instance(false)) {
            assertEquals(List.of(), s3.calls);
            assertEquals(1, i.count("remote_pending_deletions"));
        }
    }

    @Test void backgroundRecoveryRetriesPendingWorkWithoutARestart() throws Exception {
        try (var i = new Instance(false)) {
            i.remote.recoveryInitialDelayMs = 10;
            i.remote.recoveryIntervalMs = 50;
            s3.fail("PUT", 1);
            assertThrows(RemoteMedia.RemoteMediaException.class, i::upload);
            assertEquals(0, i.count("tracks"));
            i.remote.start();
            try {
                long deadline = System.nanoTime() + java.util.concurrent.TimeUnit.SECONDS.toNanos(10);
                while (i.count("tracks") == 0 && System.nanoTime() < deadline) Thread.sleep(25);
            } finally { i.remote.stop(); }
            assertEquals(1, i.count("tracks"));
            assertEquals(0, i.count("remote_pending_uploads"));
            assertEquals(List.of(), i.staged());
        }
    }

    @Test void retryingADeleteAfterTheRowWasRemovedResumesItInsteadOfAnswering404() throws Exception {
        try (var i = new Instance()) {
            i.upload();
            s3.fail("DELETE", 1);
            assertThrows(RemoteMedia.RemoteMediaException.class, () -> i.store.delete(id));
            assertEquals(1, i.count("remote_pending_deletions"));
            i.store.delete(id); // the client retry completes the retained intent
            assertEquals(0, i.count("remote_pending_deletions"));
            assertTrue(s3.objects.isEmpty());
            assertEquals(404, assertThrows(ResponseStatusException.class, () -> i.store.delete(id)).getStatusCode().value()); // truly absent now
        }
    }

    @Test void deletionIsLogicalOnlyAndIsConfirmedByTheNameNoLongerBeingServed() throws Exception {
        try (var i = new Instance()) {
            i.upload();
            i.store.delete(id);
            assertTrue(s3.objects.isEmpty());
            assertEquals(1, s3.history.get(FakeS3.key(id)).size()); // the provider still retains the old version; this app neither reads nor purges it
            assertTrue(i.remote.media().head(id).isEmpty());
            var report = new Findings(); i.remote.reconcile(true, report);
            assertEquals(Set.of(), report.kinds());
            assertTrue(s3.calls.stream().noneMatch(c -> c.query() != null && c.query().contains("versionId")));
            assertTrue(i.upload().created()); // re-upload stores a newer version and verifies it
            assertEquals(2, s3.history.get(FakeS3.key(id)).size());
            assertTrue(i.store.uploadPresent(id));
        }
    }

    @Test void aDeleteThatTheStoreStillServesIsNeverReportedAsDoneAndRecoversOnceItTakesEffect() throws Exception {
        try (var i = new Instance()) {
            i.upload();
            s3.ignoreDeletes = true;
            assertThrows(RemoteMedia.RemoteMediaException.class, () -> i.store.delete(id));
            assertEquals(1, i.count("remote_pending_deletions"));
            assertEquals(0, i.count("tracks")); // unpublished regardless
            s3.ignoreDeletes = false;
            i.remote.recover();
            assertEquals(0, i.count("remote_pending_deletions"));
            assertTrue(s3.objects.isEmpty());
        }
    }

    @Test void earlyRemoteFailuresAndConflictsLeaveNoUnreferencedStagingFile() throws Exception {
        try (var i = new Instance()) {
            i.upload();
            s3.fail("HEAD", 1); // duplicate presence check fails before any intent exists
            assertThrows(RemoteMedia.RemoteMediaException.class, i::upload);
            assertEquals(List.of(), i.staged());
            i.store.delete(id);
            i.upload();
            s3.fail("DELETE", 1);
            assertThrows(RemoteMedia.RemoteMediaException.class, () -> i.store.delete(id));
            s3.fail("DELETE", 1); // pending delete cannot be completed, so the re-upload stops before recording an intent
            assertThrows(RemoteMedia.RemoteMediaException.class, i::upload);
            assertEquals(List.of(), i.staged());
            assertEquals(0, i.count("remote_pending_uploads"));
        }
    }

    @Test void theLibraryLockIsNotHeldWhileTheNetworkIsSlow() throws Exception {
        try (var i = new Instance(); var pool = java.util.concurrent.Executors.newSingleThreadExecutor()) {
            java.util.function.Consumer<String> probe = key -> {
                try { pool.submit(() -> { try (var lock = i.directory.coordinate()) { return i.count("tracks"); } }).get(3, java.util.concurrent.TimeUnit.SECONDS); }
                catch (Exception failure) { throw new AssertionError("library lock held across a remote call", failure); }
            };
            s3.beforePut = probe;
            i.upload();
            s3.beforeDelete = probe;
            i.store.delete(id);
        }
    }

    @Test void deleteAndDuplicateUploadOfTheSameContentNeverReportOrResurrectADeletedTrack() throws Exception {
        try (var i = new Instance(); var pool = java.util.concurrent.Executors.newCachedThreadPool()) {
            i.upload();
            var inDelete = new java.util.concurrent.CountDownLatch(1);
            var release = new java.util.concurrent.CountDownLatch(1);
            s3.beforeDelete = key -> { inDelete.countDown(); try { release.await(10, java.util.concurrent.TimeUnit.SECONDS); } catch (InterruptedException e) { throw new AssertionError(e); } };
            var deletion = pool.submit(() -> { i.store.delete(id); return null; });
            assertTrue(inDelete.await(5, java.util.concurrent.TimeUnit.SECONDS));
            assertEquals(409, assertThrows(ResponseStatusException.class, i::upload).getStatusCode().value()); // not "already present"
            assertEquals(409, assertThrows(ResponseStatusException.class, () -> i.store.delete(id)).getStatusCode().value());
            assertEquals(List.of(), i.staged());
            release.countDown();
            deletion.get(10, java.util.concurrent.TimeUnit.SECONDS);
            s3.beforeDelete = key -> { };
            assertEquals(0, i.count("tracks"));
            assertTrue(s3.objects.isEmpty()); // the interleaved upload did not resurrect it
            assertTrue(i.upload().created());
        }
    }

    @Test void concurrentIdenticalUploadsPublishOnceAndTheLoserIsToldToRetry() throws Exception {
        try (var i = new Instance(); var pool = java.util.concurrent.Executors.newCachedThreadPool()) {
            var inPut = new java.util.concurrent.CountDownLatch(1);
            var release = new java.util.concurrent.CountDownLatch(1);
            s3.beforePut = key -> { inPut.countDown(); try { release.await(10, java.util.concurrent.TimeUnit.SECONDS); } catch (InterruptedException e) { throw new AssertionError(e); } };
            var first = pool.submit(i::upload);
            assertTrue(inPut.await(5, java.util.concurrent.TimeUnit.SECONDS));
            assertEquals(409, assertThrows(ResponseStatusException.class, i::upload).getStatusCode().value());
            assertEquals(409, assertThrows(ResponseStatusException.class, () -> i.store.delete(id)).getStatusCode().value());
            assertEquals(0, i.count("tracks")); // still unpublished while the bytes are in flight
            release.countDown();
            assertTrue(first.get(10, java.util.concurrent.TimeUnit.SECONDS).created());
            assertEquals(1, i.count("tracks"));
            assertEquals(List.of(), i.staged());
        }
    }

    @Test void publishingRequiresTheStoredBytesToMatchNotJustTheirSizeAndMetadata() throws Exception {
        try (var i = new Instance()) {
            s3.flipPuts = true; // same length, same signed hash metadata, different content
            assertThrows(StorageOperations.UploadFailedException.class, i::upload);
            assertEquals(0, i.count("tracks"));
            assertEquals("FAILED", i.db.queryForObject("SELECT state FROM remote_pending_uploads", String.class));
            i.remote.recover(); // recovery does not publish failed intents either
            assertEquals(0, i.count("tracks"));
        }
    }

    @Test void recoveryAlsoRefusesToPublishAnObjectWhoseBytesDoNotVerify() throws Exception {
        try (var i = new Instance()) {
            s3.fail("HEAD", 1);
            assertThrows(RemoteMedia.RemoteMediaException.class, i::upload);
            for (String name : i.staged()) Files.delete(root.resolve("music/remote").resolve(name)); // bytes lost; only the remote object remains
            byte[] flipped = tone.clone(); flipped[200] ^= 1;
            s3.objects.put(FakeS3.key(id), new FakeS3.Object(flipped, id));
            i.remote.recover();
            assertEquals(0, i.count("tracks"));
            assertEquals("FAILED", i.db.queryForObject("SELECT state FROM remote_pending_uploads", String.class));
        }
    }

    @Test void aRetryKeepsTheFailedAttemptAsEvidenceAndReconcileReportsIt() throws Exception {
        try (var i = new Instance()) {
            s3.flipPuts = true;
            assertThrows(StorageOperations.UploadFailedException.class, i::upload);
            assertEquals(1, i.staged().size());
            s3.flipPuts = false;
            assertTrue(i.upload().created());
            assertEquals(1, i.count("tracks"));
            assertEquals(0, i.count("remote_pending_uploads"));
            assertEquals(1, i.count("remote_failed_uploads"));
            String kept = i.db.queryForObject("SELECT quarantined_name FROM remote_failed_uploads", String.class);
            assertArrayEquals(tone, Files.readAllBytes(root.resolve("music/remote/quarantine").resolve(kept)));
            i.remote.recover(); // cleanup never touches the evidence
            assertTrue(Files.exists(root.resolve("music/remote/quarantine").resolve(kept)));
            var report = new Findings(); i.remote.reconcile(false, report);
            assertEquals(Set.of("FAILED_UPLOAD_EVIDENCE"), report.kinds());
        }
    }

    byte[] secondTone() throws IOException {
        var twice = new java.io.ByteArrayOutputStream();
        twice.write(tone); twice.write(tone);
        return twice.toByteArray();
    }

    @Test void aPersistentlyFailingUploadBacksOffThenGivesUpAndNeverBlocksOtherPendingUploads() throws Exception {
        try (var i = new Instance(false)) {
            i.remote.recoveryMaxAttempts = 3;
            byte[] other = secondTone();
            String otherId = FakeS3.sha(other);
            s3.fail("PUT", 1);
            assertThrows(RemoteMedia.RemoteMediaException.class, i::upload);
            s3.fail("PUT", 1);
            assertThrows(RemoteMedia.RemoteMediaException.class, () -> i.store.upload(new ByteArrayInputStream(other), "two.mp3", other.length));
            assertEquals(2, i.count("remote_pending_uploads"));
            s3.rejectPutKeys.add(FakeS3.key(id)); // this one can never succeed
            long puts = s3.count("PUT");
            i.remote.recover();
            assertEquals(puts + 2, s3.count("PUT")); // the poison upload failed; the other was published in the same pass
            assertEquals(1, i.count("tracks"));
            assertEquals(otherId, i.db.queryForObject("SELECT id FROM tracks", String.class));
            assertEquals(1, i.db.queryForObject("SELECT attempts FROM remote_pending_uploads", Integer.class));
            long afterFirst = s3.count("PUT");
            i.remote.recover(); // still backing off: nothing is re-sent
            assertEquals(afterFirst, s3.count("PUT"));
            for (int pass = 0; pass < 5; pass++) { i.db.update("UPDATE remote_pending_uploads SET next_attempt_ms = 0"); i.remote.recover(); }
            assertEquals(afterFirst + 2, s3.count("PUT")); // bounded: 3 attempts in total, then it stops
            assertEquals("FAILED", i.db.queryForObject("SELECT state FROM remote_pending_uploads", String.class));
            assertTrue(i.db.queryForObject("SELECT reason FROM remote_pending_uploads", String.class).startsWith("Gave up after 3"));
            assertEquals(1, i.staged().size()); // bytes kept as evidence
            s3.rejectPutKeys.clear();
            assertTrue(i.upload().created()); // an explicit retry still works, keeping the evidence
            assertEquals(1, i.count("remote_failed_uploads"));
        }
    }

    @Test void recoveryDoesNotResendAnObjectThatAlreadyVerified() throws Exception {
        try (var i = new Instance(false)) {
            s3.fail("HEAD", 1); // the PUT landed but the client-visible attempt failed
            assertThrows(RemoteMedia.RemoteMediaException.class, i::upload);
            assertEquals(1, s3.count("PUT"));
            i.remote.recover();
            assertEquals(1, s3.count("PUT"));
            assertEquals(1, i.count("tracks")); // visible failure, later published by recovery: documented behaviour
        }
    }

    @Test void conflictingMutationsAreExcludedAcrossProcessesSharingTheDataDirectory() throws Exception {
        try (var i = new Instance()) {
            i.upload();
            i.db.update("DELETE FROM tracks"); // as after a crash between unpublishing and deleting the object
            i.db.update("INSERT INTO remote_pending_deletions VALUES (?)", id);
            var holder = new ProcessBuilder(Path.of(System.getProperty("java.home"), "bin", "java").toString(), "-cp", System.getProperty("java.class.path"),
                    "dev.normalbias.api.RemoteIdLockHolder", root.toString(), id).redirectErrorStream(true).start();
            try {
                var reader = new java.io.BufferedReader(new java.io.InputStreamReader(holder.getInputStream()));
                assertEquals("LOCKED", reader.readLine());
                s3.calls.clear();
                assertEquals(409, assertThrows(ResponseStatusException.class, () -> i.store.delete(id)).getStatusCode().value());
                assertEquals(409, assertThrows(ResponseStatusException.class, i::upload).getStatusCode().value());
                i.remote.recover();
                assertTrue(s3.calls.stream().noneMatch(c -> c.key() != null && c.key().contains(id)), "no storage access while another process holds the track");
                assertEquals(1, i.count("remote_pending_deletions"));
                assertTrue(s3.objects.containsKey(FakeS3.key(id)));
                assertEquals(List.of(), i.staged());
            } finally { holder.destroy(); holder.waitFor(); }
            i.remote.recover(); // the OS released the lock when that process died
            assertEquals(0, i.count("remote_pending_deletions"));
            assertTrue(s3.objects.isEmpty());
        }
    }

    @Test void failedRecoveryAttemptsAreScheduledWithExponentialBackoffAndSkippedUntilDue() throws Exception {
        try (var i = new Instance(false)) {
            i.remote.recoveryBackoffMs = 1000;
            i.remote.recoveryMaxAttempts = 8;
            s3.fail("PUT", 1);
            assertThrows(RemoteMedia.RemoteMediaException.class, i::upload);
            s3.rejectPutKeys.add(FakeS3.key(id));
            for (int attempt = 1; attempt <= 3; attempt++) {
                i.db.update("UPDATE remote_pending_uploads SET next_attempt_ms = 0");
                long before = System.currentTimeMillis();
                i.remote.recover();
                long next = i.db.queryForObject("SELECT next_attempt_ms FROM remote_pending_uploads", Long.class);
                long delay = 1000L << (attempt - 1);
                assertTrue(next >= before + delay && next <= System.currentTimeMillis() + delay, "attempt " + attempt + " delay " + (next - before));
                assertEquals(attempt, i.db.queryForObject("SELECT attempts FROM remote_pending_uploads", Integer.class));
            }
            long calls = s3.count("PUT") + s3.count("HEAD") + s3.count("GET");
            i.remote.recover(); // not yet due
            assertEquals(calls, s3.count("PUT") + s3.count("HEAD") + s3.count("GET"));
            assertEquals(3, i.db.queryForObject("SELECT attempts FROM remote_pending_uploads", Integer.class));
        }
    }

    @Test void theBackoffIsCappedAtOneHour() throws Exception {
        try (var i = new Instance(false)) {
            i.remote.recoveryBackoffMs = 60000;
            i.remote.recoveryMaxAttempts = 100;
            s3.fail("PUT", 1);
            assertThrows(RemoteMedia.RemoteMediaException.class, i::upload);
            s3.rejectPutKeys.add(FakeS3.key(id));
            i.db.update("UPDATE remote_pending_uploads SET attempts = 20, next_attempt_ms = 0");
            long before = System.currentTimeMillis();
            i.remote.recover();
            long next = i.db.queryForObject("SELECT next_attempt_ms FROM remote_pending_uploads", Long.class);
            assertTrue(next >= before + 3_600_000L && next <= System.currentTimeMillis() + 3_600_000L);
        }
    }
}
