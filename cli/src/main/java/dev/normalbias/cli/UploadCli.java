package dev.normalbias.cli;

import java.io.*;
import java.net.*;
import java.net.http.*;
import java.nio.ByteBuffer;
import java.nio.file.*;
import java.nio.file.attribute.BasicFileAttributes;
import java.nio.file.attribute.AclEntryType;
import java.nio.file.attribute.AclFileAttributeView;
import java.nio.file.attribute.PosixFileAttributeView;
import java.time.Duration;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;
import java.util.Locale;
import java.util.ArrayList;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.Flow;

/** Sequential, streaming directory uploader. All music transfers go through the HTTP API. */
public final class UploadCli {
    private final AtomicBoolean cancelled = new AtomicBoolean();
    private volatile CompletableFuture<?> inFlight;

    public void cancel() {
        cancelled.set(true);
        var request = inFlight;
        if (request != null) request.cancel(true);
    }

    public static void main(String[] args) {
        var positional = new ArrayList<String>(); Path tokenFile = null;
        String username = null; boolean dryRun = false;
        for (String argument : args) {
            if (argument.startsWith("--token-file=") && tokenFile == null) tokenFile = Path.of(argument.substring(13));
            else if (argument.startsWith("--username=") && username == null) username = argument.substring(11);
            else if (argument.equals("--dry-run") && !dryRun) dryRun = true;
            else positional.add(argument);
        }
        if (positional.size() < 1 || positional.size() > 2 || positional.stream().anyMatch(value -> value.startsWith("--"))
                || username != null && (username.isBlank() || tokenFile != null)
                || dryRun && (username != null || tokenFile != null)) {
            System.err.println("Usage: upload DIRECTORY [ORIGIN] [--dry-run | --username=NAME | --token-file=PATH]");
            System.exit(2);
        }
        UploadCli cli = new UploadCli();
        Thread hook = new Thread(() -> {
            cli.cancel();
            System.err.println("Cancelled. Completed tracks remain; retrying the directory deduplicates exact files.");
        });
        Runtime.getRuntime().addShutdownHook(hook);
        int status;
        try {
            Path directory = Path.of(positional.getFirst());
            URI origin = URI.create(positional.size() == 2 ? positional.get(1) : "http://127.0.0.1:8080");
            if (dryRun) {
                status = cli.dryRun(directory, System.out);
            } else if (tokenFile != null) {
                status = cli.run(directory, origin, System.out, readToken(tokenFile));
            } else if (username != null || !isLoopback(origin)) {
                validateBase(origin, true);
                validateDirectory(directory);
                Console console = System.console();
                if (console == null) throw new IllegalArgumentException("Account login requires an interactive console");
                if (username == null) username = console.readLine("Username: ");
                if (username == null || username.isBlank()) throw new IllegalArgumentException("Username is required");
                char[] password = console.readPassword("Password: ");
                if (password == null) throw new IllegalArgumentException("Password is required");
                try { status = AccountUpload.run(cli, directory, origin, username, password, System.out); }
                finally { java.util.Arrays.fill(password, '\0'); }
            } else {
                status = cli.run(directory, origin, System.out);
            }
        } catch (Exception e) {
            System.err.println("Upload failed: " + e.getMessage());
            status = 2;
        }
        Runtime.getRuntime().removeShutdownHook(hook);
        System.exit(status);
    }

    public int run(Path directory, URI base, PrintStream out) throws IOException {
        return run(directory, base, out, null);
    }
    public int run(Path directory, URI base, PrintStream out, String token) throws IOException {
        validateBase(base, token != null);
        if (token != null && !token.matches("[a-f0-9]{64}"))
            throw new IllegalArgumentException("Authenticated uploads require a valid token");
        validateDirectory(directory);
        if (cancelled.get()) { out.println("Cancelled: 0 stored, 0 duplicates, 0 failed"); return 130; }
        int[] counts = new int[3]; // created, duplicate, failed
        int[] consecutiveUploadFailures = {0};
        boolean[] serviceFailed = {false};
        try (HttpClient client = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(10))
                .followRedirects(HttpClient.Redirect.NEVER).build()) {
            final UploadActions actions;
            try { actions = token == null ? new UploadActions(base.resolve("/api/tracks"), null) : discoverUpload(client, base, token); }
            catch (InterruptedException interrupted) { Thread.currentThread().interrupt(); cancel(); return 130; }
            catch (IOException refused) {
                out.println("Upload discovery failed: " + (refused.getMessage() == null ? refused.getClass().getSimpleName() : refused.getMessage()));
                return 1;
            }
            if (actions.check() == null)
                out.println("Server does not advertise a duplicate check; duplicates will require a full upload.");
            Files.walkFileTree(directory, new SimpleFileVisitor<>() {
                @Override public FileVisitResult preVisitDirectory(Path dir, BasicFileAttributes attrs) {
                    return cancelled.get() ? FileVisitResult.TERMINATE : FileVisitResult.CONTINUE;
                }
                @Override public FileVisitResult visitFile(Path file, BasicFileAttributes attrs) {
                    if (cancelled.get()) return FileVisitResult.TERMINATE;
                    if (!attrs.isRegularFile() || !file.getFileName().toString().toLowerCase(Locale.ROOT).endsWith(".mp3")) {
                        return FileVisitResult.CONTINUE;
                    }
                    long started = System.nanoTime();
                    boolean checking = false;
                    boolean uploading = false;
                    try {
                        if (actions.check() != null) {
                            out.printf("Checking %s (%d bytes)%n", directory.relativize(file), attrs.size());
                            String hash = sha256(file);
                            var current = Files.readAttributes(file, BasicFileAttributes.class, LinkOption.NOFOLLOW_LINKS);
                            if (!current.isRegularFile() || current.size() != attrs.size()
                                    || !current.lastModifiedTime().equals(attrs.lastModifiedTime()))
                                throw new IOException("File changed while hashing; retry with an unchanged source");
                            URI target = URI.create(actions.check().toASCIIString()
                                    + (actions.check().getRawQuery() == null ? "?" : "&") + "sha256=" + hash);
                            var builder = HttpRequest.newBuilder(target).timeout(Duration.ofMinutes(2)).GET();
                            if (token != null) builder.header("Authorization", "Bearer " + token);
                            checking = true;
                            int status = checkWithRetry(client, builder.build(), out).statusCode();
                            if (status != 200 && status != 204)
                                throw new IOException("Duplicate check returned HTTP " + status + "; stopping before any further uploads");
                            checking = false;
                            if (status == 200) {
                                counts[1]++;
                                consecutiveUploadFailures[0] = 0;
                                out.println("Already present (skipped upload)");
                                return cancelled.get() ? FileVisitResult.TERMINATE : FileVisitResult.CONTINUE;
                            }
                        }
                        if (cancelled.get()) return FileVisitResult.TERMINATE;
                        out.printf("Uploading %s (%d bytes)%n", directory.relativize(file), attrs.size());
                        var publisher = new ProgressPublisher(HttpRequest.BodyPublishers.ofFile(file), out);
                        String name = URLEncoder.encode(file.getFileName().toString(), java.nio.charset.StandardCharsets.UTF_8);
                        URI target = URI.create(actions.upload().toASCIIString() + (actions.upload().getRawQuery() == null ? "?" : "&") + "filename=" + name);
                        var builder = HttpRequest.newBuilder(target)
                                .header("Content-Type", "audio/mpeg").timeout(Duration.ofMinutes(30))
                                .POST(publisher);
                        if (token != null) builder.header("Authorization", "Bearer " + token);
                        HttpRequest request = builder.build();
                        uploading = true;
                        HttpResponse<Void> response = send(client, request);
                        if (response.statusCode() == 201) {
                            counts[0]++; consecutiveUploadFailures[0] = 0; out.println("Stored");
                        } else if (response.statusCode() == 200) {
                            counts[1]++; consecutiveUploadFailures[0] = 0; out.println("Already present");
                        }
                        else {
                            counts[2]++;
                            out.printf(Locale.ROOT, "Failed: HTTP %d (after %.1f seconds)%n",
                                    response.statusCode(), (System.nanoTime() - started) / 1_000_000_000.0);
                            if (response.statusCode() == 401 || response.statusCode() == 403) {
                                serviceFailed[0] = true; out.println("Upload access refused. Check the credential before retrying.");
                            } else if (response.statusCode() == 404 || response.statusCode() == 405
                                    || response.statusCode() == 429 || response.statusCode() > 500
                                    || response.statusCode() >= 300 && response.statusCode() < 400) {
                                serviceFailed[0] = true;
                                out.println("Stopping: upload service unavailable, rate limited or action no longer valid. Check the service before retrying.");
                            } else {
                                serviceFailed[0] = !continueAfterUploadFailure(client, base, token, actions,
                                        consecutiveUploadFailures, out, response.statusCode() == 500);
                            }
                        }
                    } catch (CancellationException e) {
                        cancelled.set(true);
                    } catch (InterruptedException e) {
                        Thread.currentThread().interrupt();
                        cancel();
                    } catch (IOException | ExecutionException e) {
                        if (!cancelled.get()) {
                            counts[2]++;
                            out.println("Failed: " + e.getMessage());
                            if (checking) {
                                serviceFailed[0] = true;
                                out.println("Stopping: duplicate check failed. Check the service before retrying.");
                            } else if (uploading) {
                                serviceFailed[0] = !continueAfterUploadFailure(client, base, token, actions,
                                        consecutiveUploadFailures, out, true);
                            }
                        }
                    } finally { inFlight = null; }
                    return cancelled.get() || serviceFailed[0] ? FileVisitResult.TERMINATE : FileVisitResult.CONTINUE;
                }
                @Override public FileVisitResult visitFileFailed(Path file, IOException failure) {
                    counts[2]++;
                    out.println("Cannot read " + file + ": " + failure.getMessage());
                    return cancelled.get() ? FileVisitResult.TERMINATE : FileVisitResult.CONTINUE;
                }
                @Override public FileVisitResult postVisitDirectory(Path dir, IOException failure) {
                    if (failure != null) { counts[2]++; out.println("Cannot finish directory " + dir); }
                    return cancelled.get() ? FileVisitResult.TERMINATE : FileVisitResult.CONTINUE;
                }
            });
        }
        out.printf("%s: %d stored, %d duplicates, %d failed%n", cancelled.get() ? "Cancelled" : "Finished",
                counts[0], counts[1], counts[2]);
        return cancelled.get() ? 130 : counts[2] > 0 ? 1 : 0;
    }

    public int dryRun(Path directory, PrintStream out) throws IOException {
        validateDirectory(directory);
        long[] counts = new long[4]; // subdirectories, MP3 files, bytes, errors
        Files.walkFileTree(directory, new SimpleFileVisitor<>() {
            @Override public FileVisitResult preVisitDirectory(Path dir, BasicFileAttributes attrs) {
                if (cancelled.get()) return FileVisitResult.TERMINATE;
                if (!dir.equals(directory)) counts[0]++;
                return FileVisitResult.CONTINUE;
            }
            @Override public FileVisitResult visitFile(Path file, BasicFileAttributes attrs) {
                if (cancelled.get()) return FileVisitResult.TERMINATE;
                if (attrs.isRegularFile() && file.getFileName().toString().toLowerCase(Locale.ROOT).endsWith(".mp3")) {
                    counts[1]++; counts[2] += attrs.size();
                }
                return FileVisitResult.CONTINUE;
            }
            @Override public FileVisitResult visitFileFailed(Path file, IOException failure) {
                counts[3]++; out.println("Cannot read " + file + ": " + failure.getMessage());
                return cancelled.get() ? FileVisitResult.TERMINATE : FileVisitResult.CONTINUE;
            }
            @Override public FileVisitResult postVisitDirectory(Path dir, IOException failure) {
                if (failure != null) { counts[3]++; out.println("Cannot finish directory " + dir + ": " + failure.getMessage()); }
                return cancelled.get() ? FileVisitResult.TERMINATE : FileVisitResult.CONTINUE;
            }
        });
        out.printf("%s: %d subfolders, %d MP3 files, %,d bytes, %d errors (no uploads or duplicate check)%n",
                cancelled.get() ? "Cancelled" : "Dry run", counts[0], counts[1], counts[2], counts[3]);
        return cancelled.get() ? 130 : counts[3] > 0 ? 1 : 0;
    }

    private static void validateDirectory(Path directory) {
        if (!Files.isDirectory(directory, LinkOption.NOFOLLOW_LINKS))
            throw new IllegalArgumentException("DIRECTORY must be a directory, not a symlink");
    }

    private static boolean isLoopback(URI base) {
        return "127.0.0.1".equals(base.getHost()) || "[::1]".equals(base.getHost());
    }

    private static void validateBase(URI base, boolean authenticated) {
        boolean loopback = isLoopback(base);
        if (!(loopback && ("http".equals(base.getScheme()) || "https".equals(base.getScheme()))
                || authenticated && "https".equals(base.getScheme()) && base.getHost() != null)
                || base.getUserInfo() != null || base.getQuery() != null || base.getFragment() != null
                || base.getPort() > 65535 || base.getRawAuthority() == null
                || !(base.getPath().isEmpty() || base.getPath().equals("/"))) {
            throw new IllegalArgumentException("API URL must be a literal loopback HTTP or HTTPS origin, or an authenticated HTTPS origin");
        }
    }

    private HttpResponse<Void> send(HttpClient client, HttpRequest request) throws InterruptedException, ExecutionException {
        var future = client.sendAsync(request, HttpResponse.BodyHandlers.discarding());
        inFlight = future;
        // Close the race between starting a request and a concurrent cancel().
        if (cancelled.get()) future.cancel(true);
        return future.get();
    }

    private boolean continueAfterUploadFailure(HttpClient client, URI base, String token, UploadActions actions,
                                               int[] consecutiveFailures, PrintStream out, boolean recheck) {
        if (++consecutiveFailures[0] >= 3) {
            out.println("Stopping: 3 consecutive upload failures. Failed files were not retried.");
            return false;
        }
        if (cancelled.get()) return false;
        if (recheck) {
            out.println("Rechecking advertised upload access before continuing; the failed POST will not be replayed.");
            try {
                var request = HttpRequest.newBuilder(base.resolve("/api")).timeout(Duration.ofSeconds(15)).GET();
                if (token != null) request.header("Authorization", "Bearer " + token);
                var response = send(client, request.build());
                if (response.statusCode() != 200)
                    throw new IOException("Discovery returned HTTP " + response.statusCode());
                if (!actions.upload().equals(action(response, base, "upload", "POST"))
                        || !java.util.Objects.equals(actions.check(), action(response, base, "check-upload", "GET")))
                    throw new IOException("Advertised upload actions changed or are no longer available");
            } catch (IOException | ExecutionException failure) {
                if (!cancelled.get())
                    out.println("Stopping: upload service unavailable or access could not be revalidated: " + failure.getMessage());
                return false;
            } catch (InterruptedException interrupted) {
                Thread.currentThread().interrupt();
                cancel();
                return false;
            } catch (CancellationException cancelledRequest) {
                cancel();
                return false;
            }
        }
        if (cancelled.get()) return false;
        out.println("Skipping failed file (" + consecutiveFailures[0]
                + "/3 consecutive upload failures); continuing with the next file.");
        return true;
    }

    private HttpResponse<Void> checkWithRetry(HttpClient client, HttpRequest request, PrintStream out)
            throws InterruptedException, ExecutionException {
        for (int attempt = 0; ; attempt++) {
            if (cancelled.get()) throw new CancellationException();
            try {
                return send(client, request);
            } catch (ExecutionException failure) {
                if (cancelled.get()) throw new CancellationException();
                if (attempt == 2 || !transientConnectionFailure(failure)) throw failure;
                int delaySeconds = attempt + 1;
                out.println("Retrying duplicate check after a connection failure (" + delaySeconds
                        + "/2) in " + delaySeconds + "s; no audio uploaded.");
                for (int remaining = delaySeconds * 10; remaining > 0; remaining--) {
                    if (cancelled.get()) throw new CancellationException();
                    Thread.sleep(100);
                }
            }
        }
    }

    private static boolean transientConnectionFailure(Throwable failure) {
        boolean transientFailure = false;
        for (Throwable cause = failure; cause != null; cause = cause.getCause()) {
            if (cause instanceof javax.net.ssl.SSLException || cause instanceof ProtocolException) return false;
            if (cause instanceof SocketException || cause instanceof SocketTimeoutException
                    || cause instanceof HttpTimeoutException || cause instanceof EOFException)
                transientFailure = true;
        }
        return transientFailure;
    }

    private String sha256(Path file) throws IOException {
        try {
            var digest = MessageDigest.getInstance("SHA-256");
            try (var input = Files.newInputStream(file, LinkOption.NOFOLLOW_LINKS)) {
                byte[] buffer = new byte[65536];
                int count;
                while ((count = input.read(buffer)) != -1) {
                    if (cancelled.get()) throw new CancellationException();
                    digest.update(buffer, 0, count);
                }
            }
            return HexFormat.of().formatHex(digest.digest());
        } catch (NoSuchAlgorithmException impossible) { throw new IllegalStateException(impossible); }
    }

    private record UploadActions(URI upload, URI check) {}

    private static UploadActions discoverUpload(HttpClient client, URI base, String token) throws IOException, InterruptedException {
        var response = client.send(HttpRequest.newBuilder(base.resolve("/api")).header("Authorization", "Bearer " + token)
                .timeout(Duration.ofSeconds(15)).GET().build(), HttpResponse.BodyHandlers.discarding());
        if (response.statusCode() != 200) throw new IOException("Discovery returned HTTP " + response.statusCode());
        URI upload = action(response, base, "upload", "POST");
        if (upload == null) throw new IOException("No upload action advertised");
        return new UploadActions(upload, action(response, base, "check-upload", "GET"));
    }

    private static URI action(HttpResponse<?> response, URI base, String relation, String method) throws IOException {
        for (String link : response.headers().allValues("Link")) {
            var match = java.util.regex.Pattern.compile("^<([^<>]+)>; rel=\"" + relation + "\"; method=\"" + method + "\"$").matcher(link);
            if (!match.matches()) continue;
            try {
                URI target = base.resolve(match.group(1));
                if (!base.getScheme().equals(target.getScheme()) || !base.getHost().equals(target.getHost()) || base.getPort() != target.getPort()
                        || target.getRawUserInfo() != null || target.getRawFragment() != null) throw new IOException("Untrusted " + relation + " action");
                return target;
            } catch (IllegalArgumentException invalid) { throw new IOException("Invalid " + relation + " action"); }
        }
        return null;
    }

    static String readToken(Path file) throws IOException {
        if (!Files.isRegularFile(file, LinkOption.NOFOLLOW_LINKS)) throw new IOException("Credential file must be a regular file, not a symlink");
        var posix = Files.getFileAttributeView(file, PosixFileAttributeView.class, LinkOption.NOFOLLOW_LINKS);
        var acl = Files.getFileAttributeView(file, AclFileAttributeView.class, LinkOption.NOFOLLOW_LINKS);
        if (posix != null) {
            var permissions = posix.readAttributes().permissions();
            if (permissions.stream().anyMatch(permission -> permission.name().startsWith("GROUP_") || permission.name().startsWith("OTHERS_")))
                throw new IOException("Credential file must be accessible only by its owner");
        } else if (acl != null) {
            var owner = acl.getOwner();
            if (acl.getAcl().stream().anyMatch(entry -> entry.type() == AclEntryType.ALLOW
                    && !entry.principal().equals(owner) && !entry.permissions().isEmpty()))
                throw new IOException("Credential file ACL must grant access only to its owner");
        } else {
            throw new IOException("Cannot verify credential file permissions on this filesystem");
        }
        byte[] bytes;
        try (var input = Files.newInputStream(file, StandardOpenOption.READ, LinkOption.NOFOLLOW_LINKS)) { bytes = input.readNBytes(129); }
        if (bytes.length > 128) throw new IOException("Invalid credential file");
        String value = new String(bytes, java.nio.charset.StandardCharsets.UTF_8).strip();
        if (!value.matches("[a-f0-9]{64}")) throw new IOException("Invalid credential file");
        return value;
    }

    private static final class ProgressPublisher implements HttpRequest.BodyPublisher {
        private final HttpRequest.BodyPublisher delegate;
        private final PrintStream out;
        ProgressPublisher(HttpRequest.BodyPublisher delegate, PrintStream out) { this.delegate = delegate; this.out = out; }
        @Override public long contentLength() { return delegate.contentLength(); }
        @Override public void subscribe(Flow.Subscriber<? super ByteBuffer> subscriber) {
            delegate.subscribe(new Flow.Subscriber<ByteBuffer>() {
                long sent;
                int lastBucket = -1;
                public void onSubscribe(Flow.Subscription subscription) { subscriber.onSubscribe(subscription); }
                public void onNext(ByteBuffer buffer) {
                    sent += buffer.remaining();
                    int percentage = contentLength() <= 0 ? 100 : (int) Math.min(100, sent * 100 / contentLength());
                    if (percentage / 10 != lastBucket) {
                        out.printf("  %,d / %,d bytes (%d%% handed to HTTP client)%n", sent, contentLength(), percentage);
                        lastBucket = percentage / 10;
                    }
                    subscriber.onNext(buffer);
                }
                public void onError(Throwable failure) { subscriber.onError(failure); }
                public void onComplete() { subscriber.onComplete(); }
            });
        }
    }
}
