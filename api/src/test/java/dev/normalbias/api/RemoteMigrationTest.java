package dev.normalbias.api;

import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.*;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.*;

import static org.junit.jupiter.api.Assertions.*;

/** Migration of a synthetic local library to the in-process fake S3. No personal media and no real B2. */
class RemoteMigrationTest {
    @TempDir Path root;
    @TempDir Path elsewhere;
    FakeS3 s3;
    byte[] tone, second = new byte[3000];
    String toneId, secondId;
    Path secondFile;

    @BeforeEach void library() throws Exception {
        s3 = new FakeS3();
        try (var input = getClass().getResourceAsStream("/tone.mp3")) { tone = input.readAllBytes(); }
        new Random(3).nextBytes(second);
        toneId = FakeS3.sha(tone);
        secondId = FakeS3.sha(second);
        var directory = new StorageDirectory(root, true);
        var source = new SqliteDataSource("jdbc:sqlite:" + root.resolve("catalogue.sqlite"));
        SchemaMigrations.migrate(Flyway.configure().dataSource(source).locations("classpath:db/sqlite").cleanDisabled(true).load());
        var db = new JdbcTemplate(source);
        var store = new TrackStore(db, new StorageOperations(db, new DataSourceTransactionManager(source), directory), 1048576);
        store.upload(new ByteArrayInputStream(tone), "tone.mp3", tone.length);
        store.edit(toneId, new com.fasterxml.jackson.databind.ObjectMapper().readTree("{\"title\":\"Edited title\",\"artist\":\"An Artist\"}"));
        // Not a valid MP3: the tool copies bytes and never parses audio.
        secondFile = root.resolve("music/" + secondId + ".mp3");
        Files.write(secondFile, second);
        db.update("INSERT INTO tracks (id, filename, title, artist, album, duration_ms, size_bytes, created_at) VALUES (?, 'two.mp3', 'Second', NULL, 'Album', 5, ?, '2026-01-01T00:00:00Z')",
                secondId, second.length);
        directory.close();
    }
    @AfterEach void stop() { s3.close(); }

    record Run(int code, String out, String err) {}

    Run run(String... args) {
        var out = new ByteArrayOutputStream();
        var err = new ByteArrayOutputStream();
        var env = Map.of("NORMALBIAS_STORAGE_B2_ENDPOINT", s3.endpoint().toString(), "NORMALBIAS_STORAGE_B2_REGION", FakeS3.REGION,
                "NORMALBIAS_STORAGE_B2_BUCKET", FakeS3.BUCKET, "NORMALBIAS_STORAGE_B2_KEY_ID", FakeS3.KEY_ID, "NORMALBIAS_STORAGE_B2_APPLICATION_KEY", FakeS3.SECRET);
        var all = new ArrayList<>(List.of("--data-dir", root.toString()));
        all.addAll(List.of(args));
        int code = RemoteMigration.run(all.toArray(String[]::new), env, new PrintStream(out, true, StandardCharsets.UTF_8), new PrintStream(err, true, StandardCharsets.UTF_8));
        return new Run(code, out.toString(StandardCharsets.UTF_8), err.toString(StandardCharsets.UTF_8));
    }

    List<byte[]> localState() throws IOException {
        return List.of(Files.readAllBytes(root.resolve("music/" + toneId + ".mp3")), Files.readAllBytes(secondFile), Files.readAllBytes(root.resolve("catalogue.sqlite")));
    }

    @Test void mustChooseDryRunOrExecuteAndNeverChangesAnythingOnUsageErrors() throws Exception {
        assertEquals(2, run().code());
        assertEquals(2, run("--dry-run", "--execute").code());
        assertEquals(2, run("--dry-run", "--replace-mismatched").code());
        assertEquals(0, s3.calls.size());
    }

    @Test void dryRunReportsThePlanWithoutWritingOrDownloading() throws Exception {
        s3.objects.put(FakeS3.key(toneId), new FakeS3.Object(tone, toneId)); // already there
        var before = localState();
        var result = run("--dry-run");
        assertEquals(0, result.code(), result.out() + result.err());
        assertTrue(result.out().contains("PRESENT"), result.out());
        assertTrue(result.out().contains("WOULD_UPLOAD"), result.out());
        assertTrue(result.out().contains("[2/2]"), result.out());
        assertEquals(0, s3.count("PUT"));
        assertEquals(0, s3.count("DELETE"));
        assertEquals(0, s3.gets().size());
        assertFalse(s3.objects.containsKey(FakeS3.key(secondId)));
        assertEquals(List.of(), s3.calls.stream().filter(c -> !c.method().equals("HEAD")).toList());
        var after = localState();
        for (int i = 0; i < before.size(); i++) assertArrayEquals(before.get(i), after.get(i));
    }

    @Test void dryRunWithoutRemoteSettingsChecksOnlyTheLocalLibrary() {
        int code = RemoteMigration.run(new String[] {"--dry-run", "--data-dir", root.toString()}, Map.of(), new PrintStream(new ByteArrayOutputStream()), new PrintStream(new ByteArrayOutputStream()));
        assertEquals(0, code);
        assertEquals(0, s3.calls.size());
        assertEquals(2, RemoteMigration.run(new String[] {"--execute", "--data-dir", root.toString()}, Map.of(), new PrintStream(new ByteArrayOutputStream()), new PrintStream(new ByteArrayOutputStream())));
    }

    @Test void executeUploadsVerifiesByReadBackKeepsSourceAndWritesAManifest() throws Exception {
        var before = localState();
        Path report = elsewhere.resolve("manifest.jsonl");
        var result = run("--execute", "--report", report.toString());
        assertEquals(0, result.code(), result.out() + result.err());
        assertTrue(result.out().contains("READY"), result.out());
        assertTrue(result.out().contains("storage mode was not changed"), result.out());
        assertArrayEquals(tone, s3.objects.get(FakeS3.key(toneId)).body());
        assertArrayEquals(second, s3.objects.get(FakeS3.key(secondId)).body());
        assertEquals(toneId, s3.objects.get(FakeS3.key(toneId)).sha256());
        assertEquals(2, s3.gets().size(), "each object is read back and hashed");
        assertEquals(0, s3.count("DELETE"));
        var after = localState();
        for (int i = 0; i < before.size(); i++) assertArrayEquals(before.get(i), after.get(i));
        var lines = Files.readAllLines(report);
        assertEquals(2, lines.size());
        assertTrue(lines.stream().anyMatch(l -> l.contains("\"title\":\"Edited title\"") && l.contains("\"artist\":\"An Artist\"") && l.contains("\"outcome\":\"UPLOADED\"")), lines.toString());
        // A second run is a no-op for the bucket: nothing is uploaded again.
        long puts = s3.count("PUT");
        var again = run("--execute");
        assertEquals(0, again.code(), again.out());
        assertTrue(again.out().contains("ALREADY_PRESENT"), again.out());
        assertEquals(puts, s3.count("PUT"));
    }

    @Test void interruptedRunResumesWithoutResendingVerifiedObjects() throws Exception {
        s3.rejectPutKeys.add(FakeS3.key(secondId));
        var first = run("--execute");
        assertEquals(1, first.code(), first.out());
        assertTrue(first.out().contains("NOT READY"), first.out());
        assertTrue(first.out().contains("FAILED"), first.out());
        assertTrue(s3.objects.containsKey(FakeS3.key(toneId)));
        assertFalse(s3.objects.containsKey(FakeS3.key(secondId)));
        long puts = s3.count("PUT");
        s3.rejectPutKeys.clear();
        var second = run("--execute");
        assertEquals(0, second.code(), second.out());
        assertEquals(puts + 1, s3.count("PUT"), "only the missing object is sent");
        assertArrayEquals(this.second, s3.objects.get(FakeS3.key(secondId)).body());
    }

    @Test void objectCorruptedInTransitIsNotReportedAsVerified() throws Exception {
        s3.flipPuts = true; // same size, same metadata: only the read-back can notice
        var result = run("--execute");
        assertEquals(1, result.code(), result.out());
        assertTrue(result.out().contains("stored bytes differ"), result.out());
        assertFalse(result.out().contains("READY: every"), result.out());
        assertEquals(0, s3.count("DELETE"));
    }

    @Test void existingMismatchedObjectIsLeftAloneUnlessReplacementIsRequested() throws Exception {
        byte[] bad = tone.clone();
        bad[bad.length / 2] ^= 1;
        s3.objects.put(FakeS3.key(toneId), new FakeS3.Object(bad, toneId));
        var preview = run("--dry-run");
        assertEquals(0, preview.code(), preview.out()); // metadata looks right; only a byte check reveals it
        var refused = run("--execute");
        assertEquals(1, refused.code(), refused.out());
        assertTrue(refused.out().contains("MISMATCH"), refused.out());
        assertArrayEquals(bad, s3.objects.get(FakeS3.key(toneId)).body());
        var replaced = run("--execute", "--replace-mismatched");
        assertEquals(0, replaced.code(), replaced.out());
        assertTrue(replaced.out().contains("REPLACED"), replaced.out());
        assertArrayEquals(tone, s3.objects.get(FakeS3.key(toneId)).body());
        assertEquals(0, s3.count("DELETE"));
    }

    @Test void corruptOrMissingLocalSourceIsNeverUploadedAndNothingLocalIsRemoved() throws Exception {
        byte[] damaged = second.clone();
        damaged[10] ^= 1;
        Files.write(secondFile, damaged);
        Files.delete(root.resolve("music/" + toneId + ".mp3"));
        var result = run("--execute");
        assertEquals(1, result.code(), result.out());
        assertTrue(result.out().contains("Local audio file is missing") && result.out().contains("SHA-256 differs"), result.out());
        assertEquals(0, s3.count("PUT"));
        assertArrayEquals(damaged, Files.readAllBytes(secondFile));
    }

    @Test void localPendingOperationsBlockReadiness() throws Exception {
        var source = new SqliteDataSource("jdbc:sqlite:" + root.resolve("catalogue.sqlite"));
        new JdbcTemplate(source).update("INSERT INTO pending_deletions VALUES (?)", "a".repeat(64));
        var result = run("--execute");
        assertEquals(1, result.code(), result.out());
        assertTrue(result.out().contains("BLOCKER"), result.out());
        assertTrue(result.out().contains("NOT READY"), result.out());
    }

    @Test void reportInsideTheLibraryIsRefused() {
        var result = run("--dry-run", "--report", root.resolve("music/report.jsonl").toString());
        assertEquals(2, result.code(), result.out());
        assertEquals(0, s3.calls.size());
    }
}
