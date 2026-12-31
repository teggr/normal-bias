package dev.normalbias.api;

import com.fasterxml.jackson.databind.*;
import dev.normalbias.cli.UploadCli;
import org.junit.jupiter.api.*;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.*;

import java.io.ByteArrayOutputStream;
import java.io.PrintStream;
import java.net.URI;
import java.net.http.*;
import java.nio.file.*;
import java.util.*;

import static org.junit.jupiter.api.Assertions.*;

/** Real HTTP in the default `required` auth mode with audio proxied from a protocol-level fake of the remote store. */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT, properties = {
        "normalbias.artwork.background-enabled=false", "normalbias.auth.mode=required", "server.ssl.enabled=false",
        "normalbias.storage.mode=b2", "normalbias.storage.b2.region=" + FakeS3.REGION, "normalbias.storage.b2.bucket=" + FakeS3.BUCKET,
        "normalbias.storage.b2.timeout-seconds=2", "normalbias.storage.b2.key-id=" + FakeS3.KEY_ID, "normalbias.storage.b2.application-key=" + FakeS3.SECRET})
class RemoteMediaHttpTest {
    static final Path DATA;
    static final FakeS3 S3;
    static {
        try { DATA = Files.createTempDirectory("normalbias-remote-http-"); S3 = new FakeS3(); }
        catch (Exception e) { throw new ExceptionInInitializerError(e); }
    }
    @DynamicPropertySource static void properties(DynamicPropertyRegistry properties) {
        properties.add("normalbias.data-dir", DATA::toString);
        properties.add("normalbias.storage.b2.endpoint", () -> S3.endpoint().toString());
    }
    @AfterAll static void stop() { S3.close(); }

    @LocalServerPort int port;
    @Autowired AuthService auth;
    @Autowired JdbcTemplate db;
    @Autowired ObjectMapper json;
    HttpClient client = HttpClient.newHttpClient();
    byte[] tone;
    String id, owner, listener;

    @BeforeEach void before() throws Exception {
        for (String table : List.of("auth_playback_grants", "auth_credentials", "auth_one_time_tokens", "auth_accounts", "auth_login_limits", "tracks", "remote_pending_uploads", "remote_pending_deletions", "remote_failed_uploads")) db.update("DELETE FROM " + table);
        S3.objects.clear(); S3.calls.clear(); S3.failures.clear(); S3.corruptPuts = false;
        S3.flipPuts = false; S3.ignoreDeletes = false; S3.stallAfterBytes = -1; S3.history.clear(); S3.hideMarkers.clear();
        auth.bootstrap("owner", AuthServiceTest.PASSWORD);
        auth.accept(auth.invitation().token(), "listener", AuthServiceTest.PASSWORD);
        owner = bearer("owner"); listener = bearer("listener");
        try (var input = getClass().getResourceAsStream("/tone.mp3")) { tone = input.readAllBytes(); }
        id = FakeS3.sha(tone);
    }
    @AfterEach void after() { client.close(); }

    HttpResponse<byte[]> request(String method, String path, byte[] body, String bearer, Map<String, String> headers) throws Exception {
        var builder = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + path));
        if (bearer != null) builder.header("Authorization", "Bearer " + bearer);
        headers.forEach(builder::header);
        return client.send(builder.method(method, body == null ? HttpRequest.BodyPublishers.noBody() : HttpRequest.BodyPublishers.ofByteArray(body)).build(), HttpResponse.BodyHandlers.ofByteArray());
    }
    String bearer(String user) throws Exception {
        var login = request("POST", "/api/auth/device-sessions", json.writeValueAsBytes(Map.of("username", user, "password", AuthServiceTest.PASSWORD)), null, Map.of("Content-Type", "application/json"));
        assertEquals(200, login.statusCode());
        return json.readTree(login.body()).path("token").asText();
    }
    void uploadWithCli() throws Exception {
        Path folder = Files.createTempDirectory(DATA, "cli-");
        Files.write(folder.resolve("tone.mp3"), tone);
        var out = new ByteArrayOutputStream();
        assertEquals(0, new UploadCli().run(folder, URI.create("http://127.0.0.1:" + port + "/"), new PrintStream(out), auth.uploadCredential("owner").token()), out.toString());
    }
    String grant(String bearer) throws Exception {
        var response = request("POST", "/api/tracks/" + id + "/playback-grants", null, bearer, Map.of());
        assertEquals(200, response.statusCode());
        return json.readTree(response.body()).path("_links").path("audio").path("href").asText();
    }
    /** Audio is only served on a track-scoped, server-issued grant, never on the bearer token alone. */
    HttpResponse<byte[]> audio(String bearer, String range) throws Exception {
        return request("GET", grant(bearer), null, null, range == null ? Map.of() : Map.of("Range", range));
    }

    @Test void cliUploadStoresRemotelyAndOnlyAuthenticatedApiProxiedPlaybackServesIt() throws Exception {
        uploadWithCli();
        assertArrayEquals(tone, S3.objects.get(FakeS3.key(id)).body());
        assertEquals(1, db.queryForObject("SELECT COUNT(*) FROM tracks", Integer.class));
        var track = request("GET", "/api/tracks/" + id, null, listener, Map.of());
        assertEquals(200, track.statusCode());
        for (String secret : List.of(FakeS3.SECRET, FakeS3.KEY_ID, FakeS3.BUCKET, S3.endpoint().getAuthority()))
            assertFalse(new String(track.body()).contains(secret), "catalogue must not leak storage details");

        S3.calls.clear();
        String audioPath = "/api/tracks/" + id + "/audio";
        assertEquals(401, request("GET", audioPath, null, null, Map.of()).statusCode());
        assertEquals(401, request("GET", audioPath + "?grant=" + "0".repeat(64), null, null, Map.of()).statusCode());
        assertEquals(401, request("HEAD", audioPath, null, null, Map.of()).statusCode());
        assertEquals(403, request("GET", audioPath, null, listener, Map.of()).statusCode()); // session token alone is not a playback grant
        assertEquals(List.of(), S3.calls); // rejected before any storage access

        var full = audio(listener, null);
        assertEquals(200, full.statusCode());
        assertArrayEquals(tone, full.body());
        assertEquals("bytes", full.headers().firstValue("Accept-Ranges").orElseThrow());
        assertEquals("audio/mpeg", full.headers().firstValue("Content-Type").orElseThrow());
        assertTrue(full.headers().firstValue("Location").isEmpty()); // proxied, never redirected to the bucket
        assertEquals(403, request("POST", "/api/tracks?filename=x.mp3", tone, listener, Map.of("Content-Type", "audio/mpeg")).statusCode());
        assertEquals(403, request("DELETE", "/api/tracks/" + id, null, listener, Map.of()).statusCode());
    }

    @Test void rangeRequestsKeepLocalSemanticsAndFetchOnlyTheRequestedBytes() throws Exception {
        uploadWithCli();
        int size = tone.length;
        assertTrue(size > 1000);
        record Case(String header, int start, int end) {}
        for (var c : List.of(new Case("bytes=0-9", 0, 9), new Case("bytes=500-", 500, size - 1), new Case("bytes=-100", size - 100, size - 1),
                new Case("bytes=" + (size - 5) + "-" + (size + 1000), size - 5, size - 1), new Case("bytes=" + (size / 2) + "-" + (size / 2), size / 2, size / 2))) {
            S3.calls.clear();
            var response = audio(listener, c.header());
            assertEquals(206, response.statusCode(), c.header());
            assertEquals("bytes " + c.start() + "-" + c.end() + "/" + size, response.headers().firstValue("Content-Range").orElseThrow());
            assertArrayEquals(Arrays.copyOfRange(tone, c.start(), c.end() + 1), response.body(), c.header());
            var gets = S3.gets();
            assertEquals(1, gets.size());
            assertEquals("bytes=" + c.start() + "-" + c.end(), gets.getFirst().range()); // seeking never downloads the whole object
        }
        S3.calls.clear();
        for (String bad : List.of("bytes=" + size + "-", "bytes=-0", "bytes=9-3")) {
            var response = audio(listener, bad);
            assertEquals(416, response.statusCode(), bad);
            assertEquals("bytes */" + size, response.headers().firstValue("Content-Range").orElseThrow());
        }
        assertEquals(0, S3.gets().size()); // unsatisfiable ranges never reach storage
        assertEquals(416, audio(listener, "bytes=oops").statusCode()); // malformed, as in local mode
        String grant = grant(listener);
        var ifRange = request("GET", grant, null, null, Map.of("Range", "bytes=0-9", "If-Range", "\"other\""));
        assertEquals(200, ifRange.statusCode());
        assertArrayEquals(tone, ifRange.body());
        S3.calls.clear();
        var head = request("HEAD", grant, null, null, Map.of("Range", "bytes=0-9"));
        assertEquals(206, head.statusCode());
        assertEquals(0, head.body().length);
        assertEquals("10", head.headers().firstValue("Content-Length").orElseThrow());
        assertEquals(0, S3.gets().size());
    }

    @Test void missingOrTamperedRemoteObjectsFailPlaybackInsteadOfServingWrongBytes() throws Exception {
        uploadWithCli();
        S3.objects.put(FakeS3.key(id), new FakeS3.Object(Arrays.copyOf(tone, tone.length - 1), id));
        var failed = audio(listener, "bytes=0-9");
        assertEquals(502, failed.statusCode());
        for (String header : List.of("Content-Range", "Accept-Ranges", "ETag")) assertTrue(failed.headers().firstValue(header).isEmpty(), header + " must not survive on an error");
        assertEquals("remote-storage-unavailable", json.readTree(failed.body()).path("code").asText());
        S3.objects.remove(FakeS3.key(id));
        assertEquals(502, audio(listener, null).statusCode());
        assertEquals(200, request("GET", "/api/tracks/" + id, null, listener, Map.of()).statusCode()); // catalogue is untouched; reconciliation reports it
    }

    @Test void storageOutageIsReportedAsRetryableAndNothingIsPublished() throws Exception {
        S3.fail("PUT", 1);
        var failed = request("POST", "/api/tracks?filename=tone.mp3", tone, owner, Map.of("Content-Type", "audio/mpeg"));
        assertEquals(502, failed.statusCode());
        assertEquals("remote-storage-unavailable", json.readTree(failed.body()).path("code").asText());
        assertEquals(0, db.queryForObject("SELECT COUNT(*) FROM tracks", Integer.class));
        assertEquals(1, db.queryForObject("SELECT COUNT(*) FROM remote_pending_uploads", Integer.class));
        var retry = request("POST", "/api/tracks?filename=tone.mp3", tone, owner, Map.of("Content-Type", "audio/mpeg"));
        assertEquals(201, retry.statusCode());
        assertEquals(0, db.queryForObject("SELECT COUNT(*) FROM remote_pending_uploads", Integer.class));
    }

    @Test void deleteRemovesTheObjectAndInspectionReportsDriftToOwnersOnly() throws Exception {
        uploadWithCli();
        S3.objects.put(FakeS3.key("c".repeat(64)), new FakeS3.Object(new byte[2], null));
        assertEquals(403, request("POST", "/api/inspections", null, listener, Map.of()).statusCode());
        var started = request("POST", "/api/inspections?mode=quick", null, owner, Map.of());
        assertEquals(202, started.statusCode());
        String statusPath = started.headers().firstValue("Location").orElseThrow();
        JsonNode status;
        long deadline = System.currentTimeMillis() + 10_000;
        do { Thread.sleep(50); status = json.readTree(request("GET", statusPath, null, owner, Map.of()).body()); }
        while (status.path("state").asText().equals("RUNNING") && System.currentTimeMillis() < deadline);
        assertEquals("COMPLETED", status.path("state").asText());
        var findings = json.readTree(request("GET", statusPath + "/findings", null, owner, Map.of()).body()).path("items");
        assertEquals(1, findings.size());
        assertEquals("ORPHAN_OBJECT", findings.get(0).path("kind").asText());

        String grant = grant(listener);
        assertEquals(204, request("DELETE", "/api/tracks/" + id, null, owner, Map.of()).statusCode());
        assertEquals(401, request("GET", grant, null, null, Map.of()).statusCode()); // grants die with the track
        assertFalse(S3.objects.containsKey(FakeS3.key(id)));
        assertEquals(404, request("POST", "/api/tracks/" + id + "/playback-grants", null, listener, Map.of()).statusCode());
    }

    @Test void aFailedObjectDeleteIsRetriedByTheClientInsteadOfAnswering404() throws Exception {
        uploadWithCli();
        S3.fail("DELETE", 1);
        assertEquals(502, request("DELETE", "/api/tracks/" + id, null, owner, Map.of()).statusCode());
        assertEquals(0, db.queryForObject("SELECT COUNT(*) FROM tracks", Integer.class));
        assertEquals(1, db.queryForObject("SELECT COUNT(*) FROM remote_pending_deletions", Integer.class));
        assertEquals(204, request("DELETE", "/api/tracks/" + id, null, owner, Map.of()).statusCode());
        assertEquals(0, db.queryForObject("SELECT COUNT(*) FROM remote_pending_deletions", Integer.class));
        assertEquals(404, request("DELETE", "/api/tracks/" + id, null, owner, Map.of()).statusCode());
        assertTrue(S3.objects.isEmpty());
    }

    @Test void aStalledRemoteBodyEndsTheRequestWithinTheIdleLimitAndLeavesTheServerResponsive() throws Exception {
        uploadWithCli();
        String grant = grant(listener);
        S3.stallAfterBytes = 100;
        S3.stallMillis = 30_000;
        long began = System.nanoTime();
        try {
            var response = request("GET", grant, null, null, Map.of());
            assertTrue(response.body().length < tone.length, "a truncated body must not look complete");
        } catch (java.io.IOException truncated) { /* connection closed mid-body is the expected outcome */ }
        assertTrue(java.time.Duration.ofNanos(System.nanoTime() - began).toSeconds() < 15);
        S3.stallAfterBytes = -1;
        assertEquals(200, audio(listener, null).statusCode());
    }

    @Test void embeddedArtworkIsServedInRemoteModeThroughTheAuthenticatedApiUsingBoundedRangeReads() throws Exception {
        var png = new java.io.ByteArrayOutputStream();
        javax.imageio.ImageIO.write(new java.awt.image.BufferedImage(20, 20, 1), "png", png);
        Path source = Files.createTempFile(DATA, "src-", ".mp3"), covered = Files.createTempFile(DATA, "cov-", ".mp3");
        Files.write(source, tone);
        var mp3 = new com.mpatric.mp3agic.Mp3File(source);
        var tag = new com.mpatric.mp3agic.ID3v24Tag();
        tag.setTitle("Covered"); tag.setAlbumImage(png.toByteArray(), "image/png");
        mp3.setId3v2Tag(tag);
        Files.delete(covered);
        mp3.save(covered.toString());
        tone = Files.readAllBytes(covered);
        id = FakeS3.sha(tone);
        uploadWithCli();
        String path = "/api/tracks/" + id + "/artwork";

        S3.calls.clear();
        assertEquals(401, request("GET", path, null, null, Map.of()).statusCode());
        assertEquals(List.of(), S3.calls); // rejected before any storage access

        var art = request("GET", path, null, listener, Map.of());
        assertEquals(200, art.statusCode());
        assertNotNull(javax.imageio.ImageIO.read(new java.io.ByteArrayInputStream(art.body())));
        assertTrue(art.headers().firstValue("Location").isEmpty());
        var gets = S3.gets();
        assertFalse(gets.isEmpty());
        for (var get : gets) assertNotNull(get.range(), "artwork must never download the whole object");
        for (var get : gets) assertTrue(get.range().startsWith("bytes=0-"), get.range());

        S3.calls.clear();
        assertEquals(200, request("GET", path, null, listener, Map.of()).statusCode()); // cached, no remote reads
        assertEquals(List.of(), S3.gets());

        // A track without embedded art still answers 404 rather than failing.
        uploadPlain(source);
    }

    void uploadPlain(Path file) throws Exception {
        byte[] plain = Files.readAllBytes(file);
        S3.calls.clear();
        Path folder = Files.createTempDirectory(DATA, "cli-");
        Files.write(folder.resolve("plain.mp3"), plain);
        var out = new ByteArrayOutputStream();
        assertEquals(0, new UploadCli().run(folder, URI.create("http://127.0.0.1:" + port + "/"), new PrintStream(out), auth.uploadCredential("owner").token()), out.toString());
        assertEquals(404, request("GET", "/api/tracks/" + FakeS3.sha(plain) + "/artwork", null, listener, Map.of()).statusCode());
    }
}
