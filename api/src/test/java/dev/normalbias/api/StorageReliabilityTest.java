package dev.normalbias.api;

import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.*;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.*;

import java.io.*;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.time.OffsetDateTime;
import java.util.*;
import static org.junit.jupiter.api.Assertions.*;

class StorageReliabilityTest {
    @TempDir Path root;
    byte[] tone;

    @BeforeEach void fixture() throws IOException {
        try (var input = getClass().getResourceAsStream("/tone.mp3")) { tone = input.readAllBytes(); }
    }

    Track track() throws IOException {
        return track(tone);
    }

    Track track(byte[] audio) throws IOException {
        Path file = root.resolve("fixture.mp3");
        Files.write(file, audio);
        String id = StorageOperations.sha256(file);
        Files.delete(file);
        return new Track(id, "tone.mp3", "Edited title", "Artist", "Album", 1000, audio.length,
                OffsetDateTime.parse("2026-11-18T00:00:00Z"));
    }

    void insert(Fixture fixture, Track track) {
        fixture.db.update("INSERT INTO tracks (id, filename, title, artist, album, duration_ms, size_bytes, created_at) VALUES (?, ?, ?, ?, ?, ?, ?, ?)", track.id(), track.filename(), track.title(),
                track.artist(), track.album(), track.durationMs(), track.sizeBytes(), track.createdAt());
    }

    void prepare(Fixture fixture, Track track) throws IOException {
        prepare(fixture, track, tone, "upload-101.part");
    }

    void prepare(Fixture fixture, Track track, byte[] audio, String name) throws IOException {
        Files.createDirectories(root.resolve("music/staging"));
        Files.write(root.resolve("music/staging/" + name), audio);
        fixture.db.update("INSERT INTO pending_uploads VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?)", track.id(), track.filename(), track.title(),
                track.artist(), track.album(), track.durationMs(), track.sizeBytes(), track.createdAt(), name);
    }

    @Test void freshMigrationsRepeatAndChecksumDriftIsRejected() throws Exception {
        try (var fixture = new Fixture(root, true)) {
            SchemaMigrations.migrate(fixture.flyway());
            assertEquals(1, fixture.db.queryForObject("SELECT COUNT(*) FROM \"flyway_schema_history\" WHERE \"success\" = TRUE AND \"version\" IS NOT NULL", Integer.class));
            fixture.db.update("UPDATE \"flyway_schema_history\" SET \"checksum\" = 0 WHERE \"version\" = '1'");
            assertThrows(RuntimeException.class, () -> SchemaMigrations.migrate(fixture.flyway()));
        }
    }

    @Test void preparedUploadRecoversAfterReopenAndCanReplayAgain() throws Exception {
        Track track = track();
        try (var fixture = new Fixture(root, true)) { prepare(fixture, track); }
        for (int replay = 0; replay < 2; replay++) {
            try (var fixture = new Fixture(root, true)) {
                var operations = fixture.operations();
                assertEquals(track, fixture.db.queryForObject("SELECT * FROM tracks", TrackStore.ROW));
                assertArrayEquals(tone, Files.readAllBytes(operations.path(track.id())));
                assertEquals(0, fixture.db.queryForObject("SELECT COUNT(*) FROM pending_uploads", Integer.class));
            }
        }
    }

    @Test void uploadMovedBeforeCatalogueCommitRecovers() throws Exception {
        Track track = track();
        try (var fixture = new Fixture(root, true)) {
            prepare(fixture, track);
            Files.move(root.resolve("music/staging/upload-101.part"), root.resolve("music/" + track.id() + ".mp3"));
        }
        try (var fixture = new Fixture(root, true)) {
            fixture.operations();
            assertEquals(track, fixture.db.queryForObject("SELECT * FROM tracks", TrackStore.ROW));
            assertEquals(0, fixture.db.queryForObject("SELECT COUNT(*) FROM pending_uploads", Integer.class));
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {"missing", "wrong-size", "wrong-hash"})
    void unrecoverableUploadIsQuarantinedAndDoesNotBlockRecoveryOrReupload(String damage) throws Exception {
        Track track = track();
        byte[] other = tone.clone(); other[other.length - 1] ^= 1;
        Track recoverable = track(other);
        try (var fixture = new Fixture(root, true)) {
            prepare(fixture, track);
            Path file = root.resolve("music/staging/upload-101.part");
            switch (damage) {
                case "missing" -> Files.delete(file);
                case "wrong-size" -> Files.writeString(file, "damaged");
                case "wrong-hash" -> Files.write(file, new byte[tone.length]);
            }
            prepare(fixture, recoverable, other, "upload-102.part");
        }
        try (var fixture = new Fixture(root, true)) {
            var operations = fixture.operations();
            assertFalse(Files.exists(root.resolve("music/staging/upload-101.part")));
            assertEquals(0, fixture.db.queryForObject("SELECT COUNT(*) FROM pending_uploads", Integer.class));
            assertEquals(1, fixture.db.queryForObject("SELECT COUNT(*) FROM tracks", Integer.class));
            assertArrayEquals(other, Files.readAllBytes(operations.path(recoverable.id())));
            Properties failed = failedRecord();
            assertEquals("FAILED", failed.getProperty("state"));
            assertEquals(track.id(), failed.getProperty("id"));
            assertEquals("upload-101.part", failed.getProperty("staging_name"));
            if (damage.equals("missing")) assertNull(failed.getProperty("quarantined_file"));
            else {
                byte[] rejected = Files.readAllBytes(root.resolve("music/quarantine").resolve(failed.getProperty("quarantined_file")));
                assertArrayEquals(damage.equals("wrong-size") ? "damaged".getBytes(StandardCharsets.UTF_8)
                        : new byte[tone.length], rejected);
            }
            var store = new TrackStore(fixture.db, operations, 1048576);
            assertFalse(store.uploadPresent(track.id()));
            assertTrue(store.upload(new ByteArrayInputStream(tone), "retry.mp3", tone.length).created());
            assertTrue(store.uploadPresent(track.id()));
        }
        try (var fixture = new Fixture(root, true)) {
            fixture.operations();
            assertEquals(2, fixture.db.queryForObject("SELECT COUNT(*) FROM tracks", Integer.class));
        }
    }

    @Test void liveIntegrityFailureReturnsExplicit500AndNextUploadOfSameContentSucceeds() throws Exception {
        try (var fixture = new Fixture(root, true)) {
            var corrupt = new java.util.concurrent.atomic.AtomicBoolean(true);
            var operations = new StorageOperations(fixture.db, new DataSourceTransactionManager(fixture.source), fixture.directory) {
                @Override void install(Track track, Path temp) throws IOException {
                    if (corrupt.getAndSet(false)) {
                        byte[] bytes = Files.readAllBytes(temp); bytes[bytes.length - 1] ^= 1;
                        Files.write(temp, bytes);
                    }
                    super.install(track, temp);
                }
            };
            var store = new TrackStore(fixture.db, operations, 1048576);
            var mvc = org.springframework.test.web.servlet.setup.MockMvcBuilders
                    .standaloneSetup(new TrackController(store, null, null)).build();
            var response = mvc.perform(org.springframework.test.web.servlet.request.MockMvcRequestBuilders
                    .post("/api/tracks").contentType("audio/mpeg").content(tone)).andReturn().getResponse();
            assertEquals(500, response.getStatus());
            assertEquals("no-store", response.getHeader("Cache-Control"));
            var json = new com.fasterxml.jackson.databind.ObjectMapper().readTree(response.getContentAsString());
            assertEquals("upload-integrity-failed", json.path("code").asText());
            assertTrue(json.path("message").asText().contains("can be uploaded again"));
            assertEquals("/api", json.path("_links").path("api").path("href").asText());
            assertEquals(0, fixture.db.queryForObject("SELECT COUNT(*) FROM pending_uploads", Integer.class));
            assertEquals(0, fixture.db.queryForObject("SELECT COUNT(*) FROM tracks", Integer.class));
            assertTrue(store.activeUploadNames().isEmpty());
            assertTrue(store.upload(new ByteArrayInputStream(tone), "retry.mp3", tone.length).created());
            assertTrue(store.uploadPresent(track().id()));
        }
    }

    @Test void failedPendingRepairPreservesCommittedMetadataAndAllowsLaterRepair() throws Exception {
        Track track = track();
        try (var fixture = new Fixture(root, true)) {
            fixture.operations();
            insert(fixture, track);
            Files.writeString(root.resolve("music/" + track.id() + ".mp3"), "original conflict");
            prepare(fixture, track);
            Files.writeString(root.resolve("music/staging/upload-101.part"), "failed repair");
            var operations = fixture.operations();
            assertEquals(track, fixture.db.queryForObject("SELECT * FROM tracks", TrackStore.ROW));
            assertEquals("original conflict", Files.readString(operations.path(track.id())));
            assertEquals(0, fixture.db.queryForObject("SELECT COUNT(*) FROM pending_uploads", Integer.class));
            var store = new TrackStore(fixture.db, operations, 1048576);
            assertFalse(store.upload(new ByteArrayInputStream(tone), "retry.mp3", tone.length).created());
            assertEquals(track, store.get(track.id()));
            assertArrayEquals(tone, Files.readAllBytes(operations.path(track.id())));
        }
    }

    @Test void quarantineFailureRetainsPendingIntentAndStagedEvidence() throws Exception {
        Track track = track();
        try (var fixture = new Fixture(root, true)) {
            var operations = fixture.operations();
            prepare(fixture, track);
            Files.writeString(root.resolve("music/staging/upload-101.part"), "damaged");
            Files.delete(root.resolve("music/quarantine"));
            Files.writeString(root.resolve("music/quarantine"), "not a directory");
            assertThrows(IOException.class, operations::recover);
            assertEquals(1, fixture.db.queryForObject("SELECT COUNT(*) FROM pending_uploads", Integer.class));
            assertEquals("damaged", Files.readString(root.resolve("music/staging/upload-101.part")));
        }
    }

    @Test void interruptedFailureCleanupKeepsEvidenceAndRecoveryClearsRemainingIntent() throws Exception {
        Track track = track();
        try (var fixture = new Fixture(root, true)) {
            var operations = fixture.operations();
            prepare(fixture, track);
            Files.writeString(root.resolve("music/staging/upload-101.part"), "damaged");
            fixture.db.execute("CREATE TRIGGER reject_cleanup BEFORE DELETE ON pending_uploads BEGIN SELECT RAISE(ABORT, 'blocked'); END");
            assertThrows(org.springframework.dao.DataAccessException.class, operations::recover);
            assertEquals(1, fixture.db.queryForObject("SELECT COUNT(*) FROM pending_uploads", Integer.class));
            Path evidence = root.resolve("music/quarantine").resolve(failedRecord().getProperty("quarantined_file"));
            assertEquals("damaged", Files.readString(evidence));
            fixture.db.execute("DROP TRIGGER reject_cleanup");
            operations.recover();
            assertEquals(0, fixture.db.queryForObject("SELECT COUNT(*) FROM pending_uploads", Integer.class));
            assertEquals("damaged", Files.readString(evidence));
            var store = new TrackStore(fixture.db, operations, 1048576);
            assertTrue(store.upload(new ByteArrayInputStream(tone), "retry.mp3", tone.length).created());
        }
    }

    private Properties failedRecord() throws IOException {
        try (var files = Files.list(root.resolve("music/quarantine"))) {
            Path record = files.filter(path -> path.toString().endsWith(".properties")).findFirst().orElseThrow();
            var result = new Properties();
            try (var reader = Files.newBufferedReader(record)) { result.load(reader); }
            return result;
        }
    }

    @Test void uploadRecoveryQuarantinesConflictingDestination() throws Exception {
        Track track = track();
        try (var fixture = new Fixture(root, true)) {
            prepare(fixture, track);
            Files.writeString(root.resolve("music/" + track.id() + ".mp3"), "conflicting bytes");
        }
        try (var fixture = new Fixture(root, true)) {
            var operations = fixture.operations();
            assertArrayEquals(tone, Files.readAllBytes(operations.path(track.id())));
            try (var files = Files.list(root.resolve("music/quarantine"))) {
                assertEquals("conflicting bytes", Files.readString(files.findFirst().orElseThrow()));
            }
        }
    }

    @Test void committedDeletionRecoversBeforeAndAfterFileRemoval() throws Exception {
        Track track = track();
        for (boolean removed : List.of(false, true)) {
            try (var fixture = new Fixture(root, true)) {
                fixture.operations();
                Files.write(root.resolve("music/" + track.id() + ".mp3"), tone);
                fixture.db.update("INSERT INTO pending_deletions VALUES (?)", track.id());
                if (removed) Files.delete(root.resolve("music/" + track.id() + ".mp3"));
            }
            try (var fixture = new Fixture(root, true)) {
                var operations = fixture.operations();
                assertFalse(Files.exists(operations.path(track.id())));
                assertEquals(0, fixture.db.queryForObject("SELECT COUNT(*) FROM pending_deletions", Integer.class));
                var store = new TrackStore(fixture.db, operations, 1048576);
                assertTrue(store.upload(new ByteArrayInputStream(tone), "tone.mp3", tone.length).created());
                store.delete(track.id());
            }
        }
    }

    @Test void legacyDeletionIsRestoredAndAmbiguousFilesAreQuarantined() throws Exception {
        Track track = track();
        try (var fixture = new Fixture(root, true)) {
            insert(fixture, track);
            Files.createDirectories(root.resolve("music/staging"));
            Files.write(root.resolve("music/staging/" + track.id() + ".part"), tone);
            Files.writeString(root.resolve("music/staging/ambiguous.part"), "preserve");
            Files.writeString(root.resolve("music/staging/upload-102.part"), "aborted request");
        }
        try (var fixture = new Fixture(root, true)) {
            var operations = fixture.operations();
            assertArrayEquals(tone, Files.readAllBytes(operations.path(track.id())));
            try (var files = Files.list(root.resolve("music/quarantine"))) {
                assertEquals("preserve", Files.readString(files.findFirst().orElseThrow()));
            }
            try (var files = Files.list(root.resolve("music/staging"))) { assertEquals(0, files.count()); }
        }
    }

    @Test void conflictingDeletionIntentFailsWithoutRemovingCataloguedAudio() throws Exception {
        Track track = track();
        try (var fixture = new Fixture(root, true)) {
            fixture.operations(); insert(fixture, track);
            Files.write(root.resolve("music/" + track.id() + ".mp3"), tone);
            fixture.db.update("INSERT INTO pending_deletions VALUES (?)", track.id());
        }
        try (var fixture = new Fixture(root, true)) {
            assertThrows(IOException.class, fixture::operations);
            assertArrayEquals(tone, Files.readAllBytes(root.resolve("music/" + track.id() + ".mp3")));
            assertEquals(1, fixture.db.queryForObject("SELECT COUNT(*) FROM tracks", Integer.class));
            assertEquals(1, fixture.db.queryForObject("SELECT COUNT(*) FROM pending_deletions", Integer.class));
        }
    }

    @Test void failedFileDeletionRetainsIntentForRestartRecovery() throws Exception {
        Track track = track();
        try (var fixture = new Fixture(root, true)) {
            var operations = fixture.operations(); insert(fixture, track);
            Path unexpected = Files.createDirectory(operations.path(track.id()));
            Files.writeString(unexpected.resolve("preserve.txt"), "evidence");
            assertThrows(IOException.class, () -> operations.delete(track));
            assertEquals(0, fixture.db.queryForObject("SELECT COUNT(*) FROM tracks", Integer.class));
            assertEquals(1, fixture.db.queryForObject("SELECT COUNT(*) FROM pending_deletions", Integer.class));
            assertEquals("evidence", Files.readString(unexpected.resolve("preserve.txt")));
            // Operator moves the unexpected directory aside, then startup can finish the intent.
            Files.move(unexpected, root.resolve("preserved-directory"));
        }
        try (var fixture = new Fixture(root, true)) {
            fixture.operations();
            assertEquals(0, fixture.db.queryForObject("SELECT COUNT(*) FROM pending_deletions", Integer.class));
        }
    }

    private static final class Fixture implements AutoCloseable {
        final StorageDirectory directory;
        final SqliteDataSource source;
        final JdbcTemplate db;
        Fixture(Path root, boolean migrate) throws Exception {
            directory = new StorageDirectory(root, true);
            source = new SqliteDataSource("jdbc:sqlite:" + root.resolve("catalogue.sqlite"));
            db = new JdbcTemplate(source);
            try { if (migrate) SchemaMigrations.migrate(flyway()); }
            catch (Exception e) { close(); throw e; }
        }
        Flyway flyway() { return Flyway.configure().dataSource(source).locations("classpath:db/sqlite").cleanDisabled(true).load(); }
        StorageOperations operations() throws IOException { return new StorageOperations(db, new DataSourceTransactionManager(source), directory); }
        @Override public void close() throws IOException { directory.close(); }
    }
}
