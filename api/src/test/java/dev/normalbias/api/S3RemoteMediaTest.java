package dev.normalbias.api;

import org.junit.jupiter.api.*;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.*;

import static org.junit.jupiter.api.Assertions.*;

class S3RemoteMediaTest {
    @TempDir Path dir;
    FakeS3 s3;
    S3RemoteMedia media;
    byte[] bytes = new byte[5000];
    String id;
    Path file;

    @BeforeEach void start() throws IOException {
        new Random(7).nextBytes(bytes);
        id = FakeS3.sha(bytes);
        file = dir.resolve("a.mp3");
        Files.write(file, bytes);
        s3 = new FakeS3();
        media = s3.client();
    }
    @AfterEach void stop() { s3.close(); }

    @Test void signatureMatchesPublishedAwsTestVector() {
        // "get-vanilla" from the AWS Signature Version 4 test suite.
        var headers = new TreeMap<>(Map.of("host", "example.amazonaws.com", "x-amz-date", "20150830T123600Z"));
        String emptyHash = FakeS3.sha(new byte[0]);
        String auth = S3RemoteMedia.SigV4.authorization("AKIDEXAMPLE", "wJalrXUtnFEMI/K7MDENG+bPxRfiCYEXAMPLEKEY", "us-east-1", "service",
                "GET", "/", "", headers, emptyHash, "20150830T123600Z");
        assertTrue(auth.endsWith("Signature=5fa00fa31553b73ebf1942676e86291e8372ff2a2260956d9b8aae1d763fbf31"), auth);
    }

    @Test void putHeadRangeListAndIdempotentDelete() throws Exception {
        assertTrue(media.head(id).isEmpty());
        media.put(id, file, bytes.length);
        media.put(id, file, bytes.length); // retries are idempotent
        var info = media.head(id).orElseThrow();
        assertEquals(bytes.length, info.size());
        assertEquals(id, info.sha256());
        try (var in = media.range(id, 100, 199, bytes.length)) { assertArrayEquals(Arrays.copyOfRange(bytes, 100, 200), in.readAllBytes()); }
        try (var in = media.read(id)) { assertArrayEquals(bytes, in.readAllBytes()); }
        s3.objects.put("audio/not-audio.txt", new FakeS3.Object(new byte[1], null));
        s3.pageSize = 1;
        var listed = media.list();
        assertEquals(2, listed.size());
        assertEquals(Set.of(id, "null"), new HashSet<>(listed.stream().map(o -> String.valueOf(o.id())).toList()));
        media.delete(id);
        media.delete(id);
        assertTrue(media.head(id).isEmpty());
    }

    @Test void rangeIsRejectedIfStoreIgnoresItOrContradictsTheCatalogue() throws Exception {
        media.put(id, file, bytes.length);
        s3.ignoreRange = true;
        assertThrows(RemoteMedia.RemoteMediaException.class, () -> media.range(id, 0, 9, bytes.length));
        s3.ignoreRange = false;
        assertThrows(RemoteMedia.RemoteMediaException.class, () -> media.range(id, 0, 9, bytes.length + 1)); // catalogue size disagrees
    }

    @Test void badCredentialsAndServerFailuresSurfaceAsRemoteErrors() throws Exception {
        var wrong = new S3RemoteMedia(s3.endpoint(), FakeS3.REGION, FakeS3.BUCKET, FakeS3.KEY_ID, "wrong-key", "audio/", java.time.Duration.ofSeconds(5));
        assertEquals(403, assertThrows(RemoteMedia.RemoteMediaException.class, () -> wrong.head(id)).status());
        s3.fail("PUT", 1);
        assertThrows(RemoteMedia.RemoteMediaException.class, () -> media.put(id, file, bytes.length));
        assertTrue(s3.objects.isEmpty());
    }

    @Test void s3RejectsAnUploadWhoseBodyDiffersFromTheSignedHash() throws Exception {
        Files.write(file, new byte[bytes.length]); // bytes changed after the hash was bound to the request
        assertEquals(400, assertThrows(RemoteMedia.RemoteMediaException.class, () -> media.put(id, file, bytes.length)).status());
    }

    @Test void remoteEndpointsMustUseHttpsUnlessLoopback() {
        assertThrows(IllegalArgumentException.class, () -> new S3RemoteMedia(java.net.URI.create("http://s3.example.com"), "r", "bucket-name", "k", "s", "audio/", java.time.Duration.ofSeconds(1)));
        assertThrows(IllegalArgumentException.class, () -> new S3RemoteMedia(java.net.URI.create("https://s3.example.com"), "r", "bucket-name", "", "s", "audio/", java.time.Duration.ofSeconds(1)));
    }

    private static String s3Signature(String method, String path, String query, Map<String, String> headers, String payload) {
        String auth = S3RemoteMedia.SigV4.authorization("AKIAIOSFODNN7EXAMPLE", "wJalrXUtnFEMI/K7MDENG/bPxRfiCYEXAMPLEKEY", "us-east-1", "s3",
                method, path, query, new TreeMap<>(headers), payload, "20130524T000000Z");
        return auth.substring(auth.indexOf("Signature=") + 10);
    }

    /** Examples from the AWS S3 "Signature Calculations for the Authorization Header" documentation, also recomputed with a separate Python implementation. */
    @Test void signatureMatchesPublishedAwsS3Examples() {
        String empty = FakeS3.sha(new byte[0]), host = "examplebucket.s3.amazonaws.com", stamp = "20130524T000000Z";
        assertEquals("f0e8bdb87c964420e857bd35b5d6ed310bd44f0170aba48dd91039c6036bdb41", s3Signature("GET", "/test.txt", "",
                Map.of("host", host, "range", "bytes=0-9", "x-amz-content-sha256", empty, "x-amz-date", stamp), empty));
        String welcome = FakeS3.sha("Welcome to Amazon S3.".getBytes(java.nio.charset.StandardCharsets.UTF_8));
        assertEquals("98ad721746da40c64f1a55b78f14c238d841ea1380cd77a1b5971af0ece108bd", s3Signature("PUT", "/test%24file.text", "",
                Map.of("date", "Fri, 24 May 2013 00:00:00 GMT", "host", host, "x-amz-content-sha256", welcome, "x-amz-date", stamp, "x-amz-storage-class", "REDUCED_REDUNDANCY"), welcome));
        assertEquals("fea454ca298b7da1c68078a5d1bdbfbbe0d65c699e0f91ac7a200a0136783543", s3Signature("GET", "/", "lifecycle=",
                Map.of("host", host, "x-amz-content-sha256", empty, "x-amz-date", stamp), empty));
        var list = new TreeMap<>(Map.of("max-keys", "2", "prefix", "J"));
        assertEquals("34b48302e7b5fa45bde8084f4b7868a86f0a534bc59db6670ed5711ef69dc6f7", s3Signature("GET", "/", S3RemoteMedia.SigV4.query(list),
                Map.of("host", host, "x-amz-content-sha256", empty, "x-amz-date", stamp), empty));
    }

    @Test void everyRequestTypeIsAcceptedByTheIndependentVerifierAndNeverNamesAVersion() throws Exception {
        media.put(id, file, bytes.length);
        media.head(id);
        media.range(id, 0, 9, bytes.length).close();
        media.read(id).close();
        s3.pageSize = 1;
        media.list();
        media.delete(id);
        assertFalse(s3.calls.isEmpty());
        for (var call : s3.calls) assertTrue(call.query() == null || !call.query().contains("versionId"), call.toString());
    }

    @Test void deleteWithoutAVersionOnlyHidesTheNameAndLeavesEarlierVersionsStored() throws Exception {
        media.put(id, file, bytes.length);
        media.delete(id);
        assertTrue(media.head(id).isEmpty());
        assertThrows(RemoteMedia.RemoteMediaException.class, () -> media.read(id));
        assertTrue(media.list().isEmpty());
        assertEquals(1, s3.hideMarkers.get(FakeS3.key(id))); // a hide marker, not a purge
        assertEquals(1, s3.history.get(FakeS3.key(id)).size()); // the old version is still stored by the provider
        media.put(id, file, bytes.length); // the same content can be stored again as a newer version
        assertEquals(id, media.head(id).orElseThrow().sha256());
        assertEquals(2, s3.history.get(FakeS3.key(id)).size());
    }

    @Test void aBodyThatStallsMidStreamFailsAfterTheIdleLimitInsteadOfBlockingForever() throws Exception {
        media.put(id, file, bytes.length);
        s3.stallAfterBytes = 100;
        s3.stallMillis = 20_000;
        var quick = s3.client(java.time.Duration.ofSeconds(1));
        long began = System.nanoTime();
        try (var in = quick.range(id, 0, bytes.length - 1, bytes.length)) {
            var failure = assertThrows(RemoteMedia.RemoteMediaException.class, in::readAllBytes);
            assertEquals(504, failure.status());
        }
        assertTrue(java.time.Duration.ofNanos(System.nanoTime() - began).toSeconds() < 10, "the stall must be cut short by the idle limit");
    }
}
