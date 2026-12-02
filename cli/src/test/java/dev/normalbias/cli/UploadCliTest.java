package dev.normalbias.cli;

import com.sun.net.httpserver.HttpServer;
import com.sun.net.httpserver.HttpsServer;
import com.sun.net.httpserver.HttpsConfigurator;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import java.io.*;
import java.net.*;
import java.nio.file.*;
import java.nio.file.attribute.*;
import java.security.KeyStore;
import javax.net.ssl.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicInteger;
import static org.junit.jupiter.api.Assertions.*;

class UploadCliTest {
    @TempDir Path dir;

    @Test void dryRunCountsEligibleFilesAndSubfoldersWithoutContactingServer() throws Exception {
        Files.writeString(dir.resolve("track.MP3"), "one");
        Files.writeString(dir.resolve("ignored.txt"), "ignored");
        Path sub = Files.createDirectory(dir.resolve("album"));
        Files.writeString(sub.resolve("two.mp3"), "two");
        Files.createDirectory(sub.resolve("empty"));
        var output = new ByteArrayOutputStream();
        assertEquals(0, new UploadCli().dryRun(dir, new PrintStream(output)));
        assertTrue(output.toString().contains("2 subfolders, 2 MP3 files, 6 bytes, 0 errors"));
        assertTrue(output.toString().contains("no uploads or duplicate check"));
    }

    @Test void hashPreflightUploadsOnlyMissingFilesAcrossReruns() throws Exception {
        byte[] audio = "audio".getBytes(java.nio.charset.StandardCharsets.UTF_8);
        Files.write(dir.resolve("track.mp3"), audio);
        String hash = java.util.HexFormat.of().formatHex(java.security.MessageDigest.getInstance("SHA-256").digest(audio));
        AtomicInteger checks = new AtomicInteger(), uploads = new AtomicInteger();
        var server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/api", exchange -> {
            assertEquals("Bearer " + "a".repeat(64), exchange.getRequestHeaders().getFirst("Authorization"));
            switch (exchange.getRequestURI().getPath()) {
                case "/api" -> {
                    exchange.getResponseHeaders().add("Link", "</receive>; rel=\"upload\"; method=\"POST\"");
                    exchange.getResponseHeaders().add("Link", "</check?mode=exact>; rel=\"check-upload\"; method=\"GET\"");
                    exchange.sendResponseHeaders(200, -1);
                }
                default -> exchange.sendResponseHeaders(404, -1);
            }
            exchange.close();
        });
        server.createContext("/check", exchange -> {
            assertEquals("GET", exchange.getRequestMethod());
            assertEquals("Bearer " + "a".repeat(64), exchange.getRequestHeaders().getFirst("Authorization"));
            assertEquals("mode=exact&sha256=" + hash, exchange.getRequestURI().getRawQuery());
            assertEquals(0, exchange.getRequestBody().readAllBytes().length);
            checks.incrementAndGet();
            exchange.sendResponseHeaders(uploads.get() == 0 ? 204 : 200, -1); exchange.close();
        });
        server.createContext("/receive", exchange -> {
            assertEquals("POST", exchange.getRequestMethod());
            assertArrayEquals(audio, exchange.getRequestBody().readAllBytes());
            uploads.incrementAndGet(); exchange.sendResponseHeaders(201, -1); exchange.close();
        });
        server.start();
        try {
            URI origin = URI.create("http://127.0.0.1:" + server.getAddress().getPort());
            var output = new ByteArrayOutputStream();
            assertEquals(0, new UploadCli().run(dir, origin, new PrintStream(output), "a".repeat(64)));
            assertTrue(output.toString().contains("Finished: 1 stored, 0 duplicates, 0 failed"));
            output.reset();
            assertEquals(0, new UploadCli().run(dir, origin, new PrintStream(output), "a".repeat(64)));
            assertEquals(2, checks.get()); assertEquals(1, uploads.get());
            assertTrue(output.toString().contains("Already present (skipped upload)"));
            assertTrue(output.toString().contains("Finished: 0 stored, 1 duplicates, 0 failed"));
            assertFalse(output.toString().contains("Uploading"));
        } finally { server.stop(0); }
    }

    @ParameterizedTest
    @ValueSource(ints = {401, 403, 404, 429, 502, 307, 201})
    void failedHashPreflightStopsWithoutUploading(int status) throws Exception {
        Files.writeString(dir.resolve("first.mp3"), "one"); Files.writeString(dir.resolve("second.mp3"), "two");
        AtomicInteger checks = new AtomicInteger(), uploads = new AtomicInteger();
        var server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/api", exchange -> {
            exchange.getResponseHeaders().add("Link", "</receive>; rel=\"upload\"; method=\"POST\"");
            exchange.getResponseHeaders().add("Link", "</check>; rel=\"check-upload\"; method=\"GET\"");
            exchange.sendResponseHeaders(200, -1); exchange.close();
        });
        server.createContext("/check", exchange -> {
            checks.incrementAndGet();
            exchange.getResponseHeaders().add("Location", "/receive");
            exchange.sendResponseHeaders(status, -1); exchange.close();
        });
        server.createContext("/receive", exchange -> { uploads.incrementAndGet(); exchange.sendResponseHeaders(201, -1); exchange.close(); });
        server.start();
        try {
            var output = new ByteArrayOutputStream();
            assertEquals(1, new UploadCli().run(dir, URI.create("http://127.0.0.1:" + server.getAddress().getPort()),
                    new PrintStream(output), "a".repeat(64)));
            assertEquals(1, checks.get()); assertEquals(0, uploads.get());
            assertTrue(output.toString().contains("Duplicate check returned HTTP " + status));
            assertTrue(output.toString().contains("Finished: 0 stored, 0 duplicates, 1 failed"));
        } finally { server.stop(0); }
    }

    @ParameterizedTest
    @ValueSource(ints = {200, 204})
    void hashPreflightRetriesConnectionFailureBeforeDecidingWhetherToUpload(int status) throws Exception {
        Files.writeString(dir.resolve("track.mp3"), "audio");
        AtomicInteger uploads = new AtomicInteger(), recovered = new AtomicInteger();
        var server = retryPreflightServer(uploads, exchange -> {
            assertEquals("GET", exchange.getRequestMethod());
            assertEquals("Bearer " + "a".repeat(64), exchange.getRequestHeaders().getFirst("Authorization"));
            if (recovered.get() != 0) exchange.sendResponseHeaders(status, -1);
            exchange.close();
        });
        try {
            var output = new ByteArrayOutputStream();
            var out = new PrintStream(output) {
                @Override public void println(String message) {
                    super.println(message);
                    if (message.startsWith("Retrying duplicate check")) {
                        assertEquals(0, uploads.get());
                        recovered.set(1);
                    }
                }
            };
            assertEquals(0, new UploadCli().run(dir, URI.create("http://127.0.0.1:" + server.getAddress().getPort()),
                    out, "a".repeat(64)));
            assertTrue(output.toString().contains("Retrying duplicate check"));
            assertEquals(status == 204 ? 1 : 0, uploads.get());
            assertTrue(output.toString().contains(status == 204
                    ? "Finished: 1 stored, 0 duplicates, 0 failed" : "Finished: 0 stored, 1 duplicates, 0 failed"));
        } finally { server.stop(0); }
    }

    @Test void hashPreflightStopsAfterTwoConnectionRetriesWithoutUploading() throws Exception {
        Files.writeString(dir.resolve("track.mp3"), "audio");
        AtomicInteger uploads = new AtomicInteger();
        var server = retryPreflightServer(uploads, exchange -> exchange.close());
        try {
            var output = new ByteArrayOutputStream();
            assertEquals(1, new UploadCli().run(dir, URI.create("http://127.0.0.1:" + server.getAddress().getPort()),
                    new PrintStream(output), "a".repeat(64)));
            assertEquals(2, output.toString().lines().filter(line -> line.startsWith("Retrying duplicate check")).count());
            assertEquals(0, uploads.get());
            assertTrue(output.toString().contains("Stopping: duplicate check failed"));
            assertTrue(output.toString().contains("Finished: 0 stored, 0 duplicates, 1 failed"));
        } finally { server.stop(0); }
    }

    @Test void cancellingHashPreflightBackoffDoesNotRetryOrUpload() throws Exception {
        Files.writeString(dir.resolve("track.mp3"), "audio");
        AtomicInteger uploads = new AtomicInteger(), checks = new AtomicInteger();
        var backoff = new CountDownLatch(1);
        var server = retryPreflightServer(uploads, exchange -> { checks.incrementAndGet(); exchange.close(); });
        try (var worker = Executors.newSingleThreadExecutor()) {
            var cli = new UploadCli();
            var output = new ByteArrayOutputStream();
            var out = new PrintStream(output) {
                @Override public void println(String message) {
                    super.println(message);
                    if (message.startsWith("Retrying duplicate check")) backoff.countDown();
                }
            };
            var result = worker.submit(() -> cli.run(dir, URI.create("http://127.0.0.1:" + server.getAddress().getPort()),
                    out, "a".repeat(64)));
            try {
                assertTrue(backoff.await(5, TimeUnit.SECONDS));
                int beforeCancel = checks.get();
                cli.cancel();
                assertEquals(130, result.get(2, TimeUnit.SECONDS));
                assertEquals(beforeCancel, checks.get());
                assertEquals(0, uploads.get());
                assertTrue(output.toString().contains("Cancelled: 0 stored, 0 duplicates, 0 failed"));
            } finally { cli.cancel(); }
        } finally { server.stop(0); }
    }

    @Test void uploadConnectionFailureIsNotReplayed() throws Exception {
        Files.writeString(dir.resolve("track.mp3"), "audio");
        AtomicInteger uploads = new AtomicInteger();
        var server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/api", exchange -> {
            exchange.getResponseHeaders().add("Link", "</receive>; rel=\"upload\"; method=\"POST\"");
            exchange.getResponseHeaders().add("Link", "</check>; rel=\"check-upload\"; method=\"GET\"");
            exchange.sendResponseHeaders(200, -1); exchange.close();
        });
        server.createContext("/check", exchange -> { exchange.sendResponseHeaders(204, -1); exchange.close(); });
        server.createContext("/receive", exchange -> {
            exchange.getRequestBody().readAllBytes();
            uploads.incrementAndGet(); exchange.close();
        });
        server.start();
        try {
            var output = new ByteArrayOutputStream();
            assertEquals(1, new UploadCli().run(dir, URI.create("http://127.0.0.1:" + server.getAddress().getPort()),
                    new PrintStream(output), "a".repeat(64)));
            assertEquals(1, uploads.get());
            assertFalse(output.toString().contains("Retrying duplicate check"));
        } finally { server.stop(0); }
    }

    private HttpServer retryPreflightServer(AtomicInteger uploads, com.sun.net.httpserver.HttpHandler check) throws IOException {
        var server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/api", exchange -> {
            exchange.getResponseHeaders().add("Link", "</receive>; rel=\"upload\"; method=\"POST\"");
            exchange.getResponseHeaders().add("Link", "</check>; rel=\"check-upload\"; method=\"GET\"");
            exchange.sendResponseHeaders(200, -1); exchange.close();
        });
        server.createContext("/check", check);
        server.createContext("/receive", exchange -> {
            exchange.getRequestBody().readAllBytes();
            uploads.incrementAndGet(); exchange.sendResponseHeaders(201, -1); exchange.close();
        });
        server.start();
        return server;
    }

    @Test void hashPreflightRejectsCrossOriginActionBeforeUploading() throws Exception {
        Files.writeString(dir.resolve("track.mp3"), "audio");
        AtomicInteger uploads = new AtomicInteger();
        var server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/api", exchange -> {
            exchange.getResponseHeaders().add("Link", "</receive>; rel=\"upload\"; method=\"POST\"");
            exchange.getResponseHeaders().add("Link", "<https://example.com/check>; rel=\"check-upload\"; method=\"GET\"");
            exchange.sendResponseHeaders(200, -1); exchange.close();
        });
        server.createContext("/receive", exchange -> { uploads.incrementAndGet(); exchange.sendResponseHeaders(201, -1); exchange.close(); });
        server.start();
        try {
            var output = new ByteArrayOutputStream();
            assertEquals(1, new UploadCli().run(dir, URI.create("http://127.0.0.1:" + server.getAddress().getPort()),
                    new PrintStream(output), "a".repeat(64)));
            assertEquals(0, uploads.get()); assertTrue(output.toString().contains("Untrusted check-upload action"));
        } finally { server.stop(0); }
    }

    @Test void cancellingHashPreflightDoesNotStartAnUpload() throws Exception {
        Files.writeString(dir.resolve("track.mp3"), "audio");
        var checking = new CountDownLatch(1);
        var release = new CountDownLatch(1);
        AtomicInteger uploads = new AtomicInteger();
        var server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/api", exchange -> {
            exchange.getResponseHeaders().add("Link", "</receive>; rel=\"upload\"; method=\"POST\"");
            exchange.getResponseHeaders().add("Link", "</check>; rel=\"check-upload\"; method=\"GET\"");
            exchange.sendResponseHeaders(200, -1); exchange.close();
        });
        server.createContext("/check", exchange -> {
            checking.countDown();
            try { release.await(10, TimeUnit.SECONDS); }
            catch (InterruptedException interrupted) { Thread.currentThread().interrupt(); }
            finally { exchange.close(); }
        });
        server.createContext("/receive", exchange -> { uploads.incrementAndGet(); exchange.sendResponseHeaders(201, -1); exchange.close(); });
        server.start();
        try (var worker = Executors.newSingleThreadExecutor()) {
            var cli = new UploadCli();
            var output = new ByteArrayOutputStream();
            var result = worker.submit(() -> cli.run(dir, URI.create("http://127.0.0.1:" + server.getAddress().getPort()),
                    new PrintStream(output), "a".repeat(64)));
            try {
                assertTrue(checking.await(5, TimeUnit.SECONDS));
                cli.cancel();
                assertEquals(130, result.get(5, TimeUnit.SECONDS));
                assertEquals(0, uploads.get());
                assertTrue(output.toString().contains("Cancelled: 0 stored, 0 duplicates, 0 failed"));
            } finally { release.countDown(); cli.cancel(); }
        } finally { server.stop(0); }
    }

    @Test void accountLoginDiscoversActionsUploadsAndSignsOut() throws Exception {
        Files.writeString(dir.resolve("track.mp3"), "audio");
        AtomicInteger uploads = new AtomicInteger(), logouts = new AtomicInteger(), uploadStatus = new AtomicInteger(201);
        String token = "a".repeat(64);
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/api", exchange -> {
            String path = exchange.getRequestURI().getPath(), method = exchange.getRequestMethod();
            String response;
            if (path.equals("/api") && method.equals("GET")) {
                if (exchange.getRequestHeaders().getFirst("Authorization") == null)
                    response = "{\"_links\":{\"device-login\":{\"href\":\"/api/login\",\"method\":\"POST\"}}}";
                else {
                    exchange.getResponseHeaders().add("Link", "</api/tracks>; rel=\"upload\"; method=\"POST\"");
                    response = "{}";
                }
            } else if (path.equals("/api/login") && method.equals("POST")) {
                var json = new com.fasterxml.jackson.databind.ObjectMapper().readTree(exchange.getRequestBody());
                assertEquals("own\"er", json.path("username").asText());
                assertEquals("pass\\word", json.path("password").asText());
                response = "{\"token\":\"" + token + "\",\"tokenType\":\"Bearer\",\"_links\":{\"session\":{\"href\":\"/api/session\",\"method\":\"GET\"}}}";
            } else if (path.equals("/api/session") && method.equals("GET")) {
                assertEquals("Bearer " + token, exchange.getRequestHeaders().getFirst("Authorization"));
                response = "{\"_links\":{\"logout\":{\"href\":\"/api/session\",\"method\":\"DELETE\"}}}";
            } else if (path.equals("/api/session") && method.equals("DELETE")) {
                assertEquals("Bearer " + token, exchange.getRequestHeaders().getFirst("Authorization"));
                logouts.incrementAndGet(); response = "{}";
            } else if (path.equals("/api/tracks") && method.equals("POST")) {
                assertEquals("Bearer " + token, exchange.getRequestHeaders().getFirst("Authorization"));
                assertEquals("audio", new String(exchange.getRequestBody().readAllBytes()));
                uploads.incrementAndGet(); exchange.sendResponseHeaders(uploadStatus.get(), -1); exchange.close(); return;
            } else { exchange.sendResponseHeaders(404, -1); exchange.close(); return; }
            byte[] bytes = response.getBytes(java.nio.charset.StandardCharsets.UTF_8);
            exchange.sendResponseHeaders(200, bytes.length);
            exchange.getResponseBody().write(bytes); exchange.close();
        });
        server.start();
        try {
            URI origin = URI.create("http://127.0.0.1:" + server.getAddress().getPort());
            var output = new ByteArrayOutputStream();
            assertEquals(0, AccountUpload.run(new UploadCli(), dir, origin, "own\"er", "pass\\word".toCharArray(), new PrintStream(output)));
            assertTrue(output.toString().contains("Server does not advertise a duplicate check"));
            assertEquals(1, uploads.get()); assertEquals(1, logouts.get());
            uploadStatus.set(403);
            assertEquals(1, AccountUpload.run(new UploadCli(), dir, origin, "own\"er", "pass\\word".toCharArray(), System.out));
            assertEquals(2, uploads.get()); assertEquals(2, logouts.get());
        } finally { server.stop(0); }
    }

    @Test void accountLoginRejectsCrossOriginLoginAction() throws Exception {
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/api", exchange -> {
            byte[] bytes = "{\"_links\":{\"device-login\":{\"href\":\"https://example.com/login\",\"method\":\"POST\"}}}".getBytes();
            exchange.sendResponseHeaders(200, bytes.length); exchange.getResponseBody().write(bytes); exchange.close();
        });
        server.start();
        try {
            var output = new ByteArrayOutputStream();
            assertEquals(1, AccountUpload.run(new UploadCli(), dir,
                    URI.create("http://127.0.0.1:" + server.getAddress().getPort()), "owner", "password".toCharArray(), new PrintStream(output)));
            assertTrue(output.toString().contains("Untrusted device-login action"));
        } finally { server.stop(0); }
    }

    @ParameterizedTest
    @ValueSource(ints = {401, 429})
    void rejectedLoginDoesNotWarnAboutAnActiveSession(int status) throws Exception {
        AtomicInteger logins = new AtomicInteger();
        var server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/api", exchange -> {
            if (exchange.getRequestMethod().equals("GET")) {
                byte[] bytes = "{\"_links\":{\"device-login\":{\"href\":\"/api/login\",\"method\":\"POST\"}}}".getBytes();
                exchange.sendResponseHeaders(200, bytes.length); exchange.getResponseBody().write(bytes);
            } else {
                logins.incrementAndGet(); exchange.getRequestBody().readAllBytes();
                exchange.sendResponseHeaders(status, -1);
            }
            exchange.close();
        });
        server.start();
        try {
            var output = new ByteArrayOutputStream();
            assertEquals(1, AccountUpload.run(new UploadCli(), dir,
                    URI.create("http://127.0.0.1:" + server.getAddress().getPort()), "owner", "password".toCharArray(), new PrintStream(output)));
            assertEquals(1, logins.get());
            assertTrue(output.toString().contains("HTTP " + status));
            assertTrue(output.toString().contains("No files were uploaded."));
            assertFalse(output.toString().contains("session may remain active"));
        } finally { server.stop(0); }
    }

    @Test void rejectsUnsafeOrigins() throws Exception {
        var cli = new UploadCli();
        for (String uri : new String[]{"http://example.com", "http://127.0.0.1/path", "https://example.com",
                "http://user@127.0.0.1", "http://127.0.0.1?query=1"}) {
            assertThrows(IllegalArgumentException.class, () -> cli.run(dir, URI.create(uri), System.out));
        }
        assertThrows(IllegalArgumentException.class, () -> cli.run(dir, URI.create("http://example.com"), System.out, "a".repeat(64)));
    }

    @Test void rejectsSymlinkRoot() throws Exception {
        Path link = dir.resolve("link");
        try {
            Files.createSymbolicLink(link, dir);
        } catch (FileSystemException | UnsupportedOperationException unavailable) {
            Assumptions.abort("Symbolic link creation unavailable: " + unavailable.getMessage());
        }
        assertThrows(IllegalArgumentException.class, () -> new UploadCli().run(link, URI.create("http://127.0.0.1"), System.out));
        Path token = dir.resolve("token"); Files.writeString(token, "a".repeat(64));
        Path tokenLink = dir.resolve("token-link"); Files.createSymbolicLink(tokenLink, token);
        assertThrows(IOException.class, () -> UploadCli.readToken(tokenLink));
    }

    @Test void cancelsAnInFlightUploadAndStartsNoFurtherFiles() throws Exception {
        // A slow local receiver ensures cancel happens during a transfer, not before discovery.
        try (var file = new RandomAccessFile(dir.resolve("large.mp3").toFile(), "rw")) {
            file.setLength(64L * 1024 * 1024);
        }
        Files.writeString(dir.resolve("second.mp3"), "second");
        CountDownLatch entered = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        AtomicInteger requests = new AtomicInteger();
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/api/tracks", exchange -> {
            requests.incrementAndGet();
            exchange.getRequestBody().read();
            entered.countDown();
            try { release.await(10, TimeUnit.SECONDS); }
            catch (InterruptedException e) { Thread.currentThread().interrupt(); }
            finally { exchange.close(); }
        });
        server.start();
        UploadCli cli = new UploadCli();
        ByteArrayOutputStream bytes = new ByteArrayOutputStream();
        try (var executor = Executors.newSingleThreadExecutor()) {
            var future = executor.submit(() -> cli.run(dir,
                    URI.create("http://127.0.0.1:" + server.getAddress().getPort()), new PrintStream(bytes)));
            assertTrue(entered.await(5, TimeUnit.SECONDS));
            cli.cancel();
            assertEquals(130, future.get(5, TimeUnit.SECONDS));
            assertEquals(1, requests.get());
            assertTrue(bytes.toString().contains("Cancelled:"));
        } finally { release.countDown(); server.stop(0); }
    }

    @Test void preCancelledRunDoesNotContactServer() throws Exception {
        Files.writeString(dir.resolve("track.mp3"), "test");
        UploadCli cli = new UploadCli();
        cli.cancel();
        assertEquals(130, cli.run(dir, URI.create("http://127.0.0.1:1"), System.out));
    }

    @Test void credentialsRequireOwnerOnlyFilesAndValidTokens() throws Exception {
        Path token = dir.resolve("upload-token"); Files.writeString(token, "a".repeat(64) + "\n");
        Assumptions.assumeTrue(Files.getFileAttributeView(token, PosixFileAttributeView.class) != null);
        Files.setPosixFilePermissions(token, java.nio.file.attribute.PosixFilePermissions.fromString("rw-------"));
        assertEquals("a".repeat(64), UploadCli.readToken(token));
        Files.setPosixFilePermissions(token, java.nio.file.attribute.PosixFilePermissions.fromString("rw-r--r--"));
        assertThrows(IOException.class, () -> UploadCli.readToken(token));
    }

    @Test void credentialsRejectInvalidTokens() throws Exception {
        assertThrows(IllegalArgumentException.class, () -> new UploadCli().run(dir, URI.create("http://127.0.0.1:1"), System.out, "invalid"));
        var cancelled = new UploadCli(); cancelled.cancel();
        assertEquals(130, cancelled.run(dir, URI.create("https://127.0.0.1:1"), System.out, "a".repeat(64)));
    }

    @Test void windowsCredentialsRejectOtherAclGrants() throws Exception {
        Path token = dir.resolve("token"); Files.writeString(token, "a".repeat(64));
        var acl = Files.getFileAttributeView(token, AclFileAttributeView.class);
        Assumptions.assumeTrue(acl != null && Files.getFileAttributeView(token, PosixFileAttributeView.class) == null);
        var owner = acl.getOwner();
        var other = acl.getAcl().stream().map(AclEntry::principal).filter(principal -> !principal.equals(owner)).findFirst().orElseThrow();
        var ownerEntry = AclEntry.newBuilder().setType(AclEntryType.ALLOW).setPrincipal(owner)
                .setPermissions(AclEntryPermission.values()).build();
        acl.setAcl(java.util.List.of(ownerEntry));
        assertEquals("a".repeat(64), UploadCli.readToken(token));
        var otherEntry = AclEntry.newBuilder().setType(AclEntryType.ALLOW).setPrincipal(other)
                .setPermissions(AclEntryPermission.READ_DATA).build();
        acl.setAcl(java.util.List.of(ownerEntry, otherEntry));
        assertThrows(IOException.class, () -> UploadCli.readToken(token));
    }

    @Test void authenticatedHttpsDiscoversAndUploadsWithoutFollowingUntrustedActions() throws Exception {
        Path store = dir.resolve("server.p12");
        String keytool = Path.of(System.getProperty("java.home"), "bin", "keytool").toString();
        var process = new ProcessBuilder(keytool, "-genkeypair", "-alias", "server", "-keyalg", "RSA",
                "-keystore", store.toString(), "-storetype", "PKCS12", "-storepass", "changeit",
                "-keypass", "changeit", "-dname", "CN=localhost", "-ext", "SAN=dns:localhost",
                "-validity", "1", "-noprompt").redirectErrorStream(true).start();
        String output = new String(process.getInputStream().readAllBytes());
        assertEquals(0, process.waitFor(), output);
        KeyStore keys = KeyStore.getInstance("PKCS12");
        try (var input = Files.newInputStream(store)) { keys.load(input, "changeit".toCharArray()); }
        var keyManagers = KeyManagerFactory.getInstance(KeyManagerFactory.getDefaultAlgorithm());
        keyManagers.init(keys, "changeit".toCharArray());
        var trustManagers = TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm());
        trustManagers.init(keys);
        SSLContext serverContext = SSLContext.getInstance("TLS");
        serverContext.init(keyManagers.getKeyManagers(), null, null);
        SSLContext trusted = SSLContext.getInstance("TLS");
        trusted.init(null, trustManagers.getTrustManagers(), null);
        SSLContext original = SSLContext.getDefault();
        HttpsServer server = HttpsServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.setHttpsConfigurator(new HttpsConfigurator(serverContext));
        AtomicInteger uploads = new AtomicInteger();
        var action = new java.util.concurrent.atomic.AtomicReference<>("/api/tracks");
        server.createContext("/api", exchange -> {
            if (exchange.getRequestURI().getPath().equals("/api")) {
                if (action.get().equals("redirect-discovery")) {
                    exchange.getResponseHeaders().add("Location", "/api/tracks");
                    exchange.sendResponseHeaders(302, -1);
                } else {
                    exchange.getResponseHeaders().add("Link", "<" + action.get() + ">; rel=\"upload\"; method=\"POST\"");
                    exchange.sendResponseHeaders(200, -1);
                }
            } else if (exchange.getRequestURI().getPath().equals("/api/redirect")) {
                exchange.getResponseHeaders().add("Location", "/api/tracks");
                exchange.sendResponseHeaders(307, -1);
            } else {
                assertEquals("Bearer " + "a".repeat(64), exchange.getRequestHeaders().getFirst("Authorization"));
                exchange.getRequestBody().readAllBytes(); uploads.incrementAndGet();
                exchange.sendResponseHeaders(201, -1);
            }
            exchange.close();
        });
        server.start();
        Path music = Files.createDirectory(dir.resolve("music")); Files.writeString(music.resolve("track.mp3"), "test");
        URI origin = URI.create("https://localhost:" + server.getAddress().getPort());
        try {
            SSLContext.setDefault(trusted);
            assertEquals(0, new UploadCli().run(music, origin, System.out, "a".repeat(64)));
            assertEquals(1, uploads.get());
            action.set("https://example.com/api/tracks");
            assertEquals(1, new UploadCli().run(music, origin, System.out, "a".repeat(64)));
            assertEquals(1, uploads.get());
            action.set("redirect-discovery");
            assertEquals(1, new UploadCli().run(music, origin, System.out, "a".repeat(64)));
            action.set("/api/redirect");
            assertEquals(1, new UploadCli().run(music, origin, System.out, "a".repeat(64)));
            assertEquals(1, uploads.get());
            assertEquals(1, new UploadCli().run(music, URI.create("https://127.0.0.1:" + server.getAddress().getPort()), System.out, "a".repeat(64)));
            SSLContext.setDefault(original);
            assertEquals(1, new UploadCli().run(music, origin, System.out, "a".repeat(64)));
            assertEquals(1, uploads.get());
        } finally { SSLContext.setDefault(original); server.stop(0); }
    }

    @Test void authenticationFailureStopsTheDirectoryAfterTheFirstRequest() throws Exception {
        Files.writeString(dir.resolve("first.mp3"), "first"); Files.writeString(dir.resolve("second.mp3"), "second");
        AtomicInteger requests = new AtomicInteger();
        var server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/api/tracks", exchange -> { requests.incrementAndGet(); exchange.getRequestBody().readAllBytes(); exchange.sendResponseHeaders(401, -1); exchange.close(); });
        server.start();
        try {
            var output = new ByteArrayOutputStream();
            assertEquals(1, new UploadCli().run(dir, URI.create("http://127.0.0.1:" + server.getAddress().getPort()), new PrintStream(output)));
            assertEquals(1, requests.get()); assertTrue(output.toString().contains("Upload access refused"));
        } finally { server.stop(0); }
    }

    @ParameterizedTest
    @ValueSource(ints = {404, 405, 429, 500, 502, 503, 307})
    void serviceFailureStopsBeforeUploadingMoreFiles(int status) throws Exception {
        Files.writeString(dir.resolve("first.mp3"), "first");
        Files.writeString(dir.resolve("second.mp3"), "second");
        AtomicInteger requests = new AtomicInteger();
        var server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/api/tracks", exchange -> {
            requests.incrementAndGet();
            exchange.getRequestBody().readAllBytes();
            exchange.sendResponseHeaders(status, -1); exchange.close();
        });
        server.start();
        try {
            var output = new ByteArrayOutputStream();
            assertEquals(1, new UploadCli().run(dir, URI.create("http://127.0.0.1:" + server.getAddress().getPort()), new PrintStream(output)));
            assertEquals(1, requests.get());
            assertTrue(output.toString().matches("(?s).*Failed: HTTP " + status + " \\(after [0-9]+\\.[0-9] seconds\\).*"));
            assertTrue(output.toString().contains("Stopping: upload service unavailable"));
            assertTrue(output.toString().contains("Finished: 0 stored, 0 duplicates, 1 failed"));
        } finally { server.stop(0); }
    }

    @Test void upload500SkipsFileAfterRevalidationWithoutReplayingPost() throws Exception {
        Files.writeString(dir.resolve("first.mp3"), "one");
        Files.writeString(dir.resolve("second.mp3"), "two");
        AtomicInteger uploads = new AtomicInteger(), discovery = new AtomicInteger();
        var server = uploadFailureServer(discovery, new AtomicInteger(200), exchange -> {
            exchange.getRequestBody().readAllBytes();
            exchange.sendResponseHeaders(uploads.incrementAndGet() == 1 ? 500 : 201, -1); exchange.close();
        });
        try {
            var output = new ByteArrayOutputStream();
            assertEquals(1, new UploadCli().run(dir, URI.create("http://127.0.0.1:" + server.getAddress().getPort()),
                    new PrintStream(output), "a".repeat(64)));
            assertEquals(2, uploads.get());
            assertEquals(2, discovery.get());
            assertTrue(output.toString().contains("Skipping failed file"));
            assertTrue(output.toString().contains("Finished: 1 stored, 0 duplicates, 1 failed"));
        } finally { server.stop(0); }
    }

    @Test void uploadFailuresStopAtThreeConsecutiveFailedFiles() throws Exception {
        for (int i = 0; i < 4; i++) Files.writeString(dir.resolve("track" + i + ".mp3"), "audio");
        AtomicInteger uploads = new AtomicInteger(), discovery = new AtomicInteger();
        var server = uploadFailureServer(discovery, new AtomicInteger(200), exchange -> {
            exchange.getRequestBody().readAllBytes();
            uploads.incrementAndGet(); exchange.sendResponseHeaders(500, -1); exchange.close();
        });
        try {
            var output = new ByteArrayOutputStream();
            assertEquals(1, new UploadCli().run(dir, URI.create("http://127.0.0.1:" + server.getAddress().getPort()),
                    new PrintStream(output), "a".repeat(64)));
            assertEquals(3, uploads.get());
            assertEquals(3, discovery.get());
            assertTrue(output.toString().contains("Stopping: 3 consecutive upload failures"));
            assertTrue(output.toString().contains("Finished: 0 stored, 0 duplicates, 3 failed"));
        } finally { server.stop(0); }
    }

    @ParameterizedTest
    @ValueSource(ints = {200, 201})
    void successfulUploadResetsConsecutiveFailureCount(int success) throws Exception {
        for (int i = 0; i < 5; i++) Files.writeString(dir.resolve("track" + i + ".mp3"), "audio");
        AtomicInteger uploads = new AtomicInteger(), discovery = new AtomicInteger();
        var server = uploadFailureServer(discovery, new AtomicInteger(200), exchange -> {
            exchange.getRequestBody().readAllBytes();
            exchange.sendResponseHeaders(uploads.incrementAndGet() == 3 ? success : 500, -1); exchange.close();
        });
        try {
            var output = new ByteArrayOutputStream();
            assertEquals(1, new UploadCli().run(dir, URI.create("http://127.0.0.1:" + server.getAddress().getPort()),
                    new PrintStream(output), "a".repeat(64)));
            assertEquals(5, uploads.get());
            assertFalse(output.toString().contains("Stopping: 3 consecutive"));
            assertTrue(output.toString().contains(success == 201
                    ? "Finished: 1 stored, 0 duplicates, 4 failed" : "Finished: 0 stored, 1 duplicates, 4 failed"));
        } finally { server.stop(0); }
    }

    @ParameterizedTest
    @ValueSource(ints = {401, 503})
    void upload500StopsWhenAccessOrServiceRevalidationFails(int unavailable) throws Exception {
        Files.writeString(dir.resolve("first.mp3"), "one");
        Files.writeString(dir.resolve("second.mp3"), "two");
        AtomicInteger uploads = new AtomicInteger(), discovery = new AtomicInteger(), discoveryStatus = new AtomicInteger(200);
        var server = uploadFailureServer(discovery, discoveryStatus, exchange -> {
            exchange.getRequestBody().readAllBytes();
            uploads.incrementAndGet(); discoveryStatus.set(unavailable);
            exchange.sendResponseHeaders(500, -1); exchange.close();
        });
        try {
            var output = new ByteArrayOutputStream();
            assertEquals(1, new UploadCli().run(dir, URI.create("http://127.0.0.1:" + server.getAddress().getPort()),
                    new PrintStream(output), "a".repeat(64)));
            assertEquals(1, uploads.get());
            assertEquals(2, discovery.get());
            assertTrue(output.toString().contains("Discovery returned HTTP " + unavailable));
            assertTrue(output.toString().contains("Finished: 0 stored, 0 duplicates, 1 failed"));
        } finally { server.stop(0); }
    }

    private HttpServer uploadFailureServer(AtomicInteger discovery, AtomicInteger discoveryStatus,
                                           com.sun.net.httpserver.HttpHandler upload) throws IOException {
        var server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/api", exchange -> {
            assertEquals("Bearer " + "a".repeat(64), exchange.getRequestHeaders().getFirst("Authorization"));
            discovery.incrementAndGet();
            exchange.getResponseHeaders().add("Link", "</receive>; rel=\"upload\"; method=\"POST\"");
            exchange.getResponseHeaders().add("Link", "</check>; rel=\"check-upload\"; method=\"GET\"");
            exchange.sendResponseHeaders(discoveryStatus.get(), -1); exchange.close();
        });
        server.createContext("/check", exchange -> { exchange.sendResponseHeaders(204, -1); exchange.close(); });
        server.createContext("/receive", upload);
        server.start();
        return server;
    }
}
