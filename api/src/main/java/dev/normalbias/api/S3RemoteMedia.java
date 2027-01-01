package dev.normalbias.api;

import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import javax.xml.XMLConstants;
import javax.xml.parsers.DocumentBuilderFactory;
import java.io.IOException;
import java.io.InputStream;
import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.util.*;
import java.util.regex.Pattern;

/** Path-style S3 client (SigV4) for B2's S3-compatible API. No SDK: the proof needs five operations. */
final class S3RemoteMedia implements RemoteMedia {
    private static final DateTimeFormatter STAMP = DateTimeFormatter.ofPattern("yyyyMMdd'T'HHmmss'Z'").withZone(ZoneOffset.UTC);
    private static final Pattern KEY = Pattern.compile("[a-f0-9]{64}\\.mp3");
    static final String META = "x-amz-meta-nb-sha256";
    private final HttpClient client;
    private final URI endpoint;
    private final String region, bucket, keyId, secret, prefix;
    private final Duration timeout;

    S3RemoteMedia(URI endpoint, String region, String bucket, String keyId, String secret, String prefix, Duration timeout) {
        if (endpoint == null || endpoint.getHost() == null || !Set.of("http", "https").contains(String.valueOf(endpoint.getScheme())))
            throw new IllegalArgumentException("Remote media endpoint must be an http(s) URL");
        boolean loopback = Set.of("localhost", "127.0.0.1", "[::1]").contains(endpoint.getHost());
        if (!endpoint.getScheme().equals("https") && !loopback)
            throw new IllegalArgumentException("Remote media endpoint must use HTTPS unless it is loopback (tests only)");
        if (!bucket.matches("[a-zA-Z0-9.\\-]{3,63}")) throw new IllegalArgumentException("Invalid bucket name");
        if (!prefix.isEmpty() && !prefix.matches("[a-zA-Z0-9_\\-]+(/[a-zA-Z0-9_\\-]+)*/")) throw new IllegalArgumentException("Prefix must be empty or like 'audio/'");
        if (keyId.isBlank() || secret.isBlank()) throw new IllegalArgumentException("Remote media credentials are required");
        this.endpoint = endpoint; this.region = region; this.bucket = bucket; this.keyId = keyId; this.secret = secret;
        this.prefix = prefix; this.timeout = timeout;
        client = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(5)).followRedirects(HttpClient.Redirect.NEVER)
                .version(HttpClient.Version.HTTP_1_1).build();
    }

    private String key(String id) { StorageOperations.requireId(id); return prefix + id + ".mp3"; }

    private HttpRequest.Builder request(String method, String path, String query, String payloadHash, Map<String, String> extra,
                                        HttpRequest.BodyPublisher body) {
        String host = endpoint.getPort() < 0 ? endpoint.getHost() : endpoint.getHost() + ":" + endpoint.getPort();
        String stamp = STAMP.format(Instant.now());
        var signed = new TreeMap<String, String>();
        signed.put("host", host);
        signed.put("x-amz-content-sha256", payloadHash);
        signed.put("x-amz-date", stamp);
        extra.forEach((name, value) -> signed.put(name.toLowerCase(Locale.ROOT), value));
        String authorization = SigV4.authorization(keyId, secret, region, "s3", method, path, query, signed, payloadHash, stamp);
        String base = endpoint.getScheme() + "://" + host + path + (query.isEmpty() ? "" : "?" + query);
        var builder = HttpRequest.newBuilder(URI.create(base)).timeout(timeout).method(method, body);
        signed.forEach((name, value) -> { if (!name.equals("host")) builder.header(name, value); });
        return builder.header("Authorization", authorization);
    }

    private static final String EMPTY = HexFormat.of().formatHex(sha256(new byte[0]));
    private String path(String key) { return "/" + bucket + "/" + key; }

    @Override public void put(String id, Path file, long size) throws IOException {
        var meta = Map.of(META, id);
        var builder = request("PUT", path(key(id)), "", id, meta, uncheckedFile(file)).header("Content-Type", "audio/mpeg");
        var response = send(builder.build(), HttpResponse.BodyHandlers.discarding());
        if (response.statusCode() != 200) throw new RemoteMediaException("Remote store rejected upload (HTTP " + response.statusCode() + ")", response.statusCode());
    }

    private static HttpRequest.BodyPublisher uncheckedFile(Path file) throws IOException {
        return HttpRequest.BodyPublishers.ofFile(file);
    }

    @Override public Optional<ObjectInfo> head(String id) throws IOException {
        var response = send(request("HEAD", path(key(id)), "", EMPTY, Map.of(), HttpRequest.BodyPublishers.noBody()).build(),
                HttpResponse.BodyHandlers.discarding());
        if (response.statusCode() == 404) return Optional.empty();
        if (response.statusCode() != 200) throw new RemoteMediaException("Remote store HEAD failed (HTTP " + response.statusCode() + ")", response.statusCode());
        long size = response.headers().firstValueAsLong("Content-Length").orElse(-1);
        return Optional.of(new ObjectInfo(key(id), id, size, response.headers().firstValue(META).orElse(null)));
    }

    @Override public InputStream range(String id, long start, long end, long expectedSize) throws IOException {
        var response = send(request("GET", path(key(id)), "", EMPTY, Map.of("range", "bytes=" + start + "-" + end), HttpRequest.BodyPublishers.noBody()).build(),
                HttpResponse.BodyHandlers.ofInputStream());
        try {
            if (response.statusCode() != 206) throw new RemoteMediaException("Remote store did not honour the range (HTTP " + response.statusCode() + ")", response.statusCode());
            String expected = "bytes " + start + "-" + end + "/" + expectedSize;
            if (!expected.equals(response.headers().firstValue("Content-Range").orElse(null)))
                throw new RemoteMediaException("Remote range does not match the catalogue (expected " + expected + ")", 502);
            if (response.headers().firstValueAsLong("Content-Length").orElse(-1) != end - start + 1)
                throw new RemoteMediaException("Remote range length mismatch", 502);
        } catch (IOException | RuntimeException failure) { response.body().close(); throw failure; }
        return new IdleTimeoutStream(response.body(), timeout);
    }

    @Override public InputStream read(String id) throws IOException {
        var response = send(request("GET", path(key(id)), "", EMPTY, Map.of(), HttpRequest.BodyPublishers.noBody()).build(), HttpResponse.BodyHandlers.ofInputStream());
        if (response.statusCode() != 200) { response.body().close(); throw new RemoteMediaException("Remote store GET failed (HTTP " + response.statusCode() + ")", response.statusCode()); }
        return new IdleTimeoutStream(response.body(), timeout);
    }

    @Override public void delete(String id) throws IOException {
        var response = send(request("DELETE", path(key(id)), "", EMPTY, Map.of(), HttpRequest.BodyPublishers.noBody()).build(), HttpResponse.BodyHandlers.discarding());
        if (!Set.of(200, 204, 404).contains(response.statusCode())) throw new RemoteMediaException("Remote store delete failed (HTTP " + response.statusCode() + ")", response.statusCode());
    }

    @Override public List<ObjectInfo> list() throws IOException {
        var result = new ArrayList<ObjectInfo>();
        String token = null;
        do {
            var query = new TreeMap<String, String>();
            query.put("list-type", "2");
            query.put("prefix", prefix);
            if (token != null) query.put("continuation-token", token);
            var response = send(request("GET", "/" + bucket, SigV4.query(query), EMPTY, Map.of(), HttpRequest.BodyPublishers.noBody()).build(),
                    HttpResponse.BodyHandlers.ofInputStream());
            try (var body = new IdleTimeoutStream(response.body(), timeout)) {
                if (response.statusCode() != 200) throw new RemoteMediaException("Remote store list failed (HTTP " + response.statusCode() + ")", response.statusCode());
                var factory = DocumentBuilderFactory.newInstance();
                factory.setFeature(XMLConstants.FEATURE_SECURE_PROCESSING, true);
                factory.setFeature("http://apache.org/xml/features/disallow-doctype-decl", true);
                var document = factory.newDocumentBuilder().parse(body);
                var contents = document.getElementsByTagName("Contents");
                for (int i = 0; i < contents.getLength(); i++) {
                    var node = (org.w3c.dom.Element) contents.item(i);
                    String key = node.getElementsByTagName("Key").item(0).getTextContent();
                    long size = Long.parseLong(node.getElementsByTagName("Size").item(0).getTextContent());
                    String name = key.startsWith(prefix) ? key.substring(prefix.length()) : key;
                    result.add(new ObjectInfo(key, KEY.matcher(name).matches() ? name.substring(0, 64) : null, size, null));
                }
                var next = document.getElementsByTagName("NextContinuationToken");
                var truncated = document.getElementsByTagName("IsTruncated");
                token = truncated.getLength() > 0 && truncated.item(0).getTextContent().equals("true") && next.getLength() > 0
                        ? next.item(0).getTextContent() : null;
            } catch (javax.xml.parsers.ParserConfigurationException | org.xml.sax.SAXException | NumberFormatException | NullPointerException bad) {
                throw new RemoteMediaException("Malformed list response from remote store", bad);
            }
        } while (token != null);
        return result;
    }

    private <T> HttpResponse<T> send(HttpRequest request, HttpResponse.BodyHandler<T> handler) throws IOException {
        try { return client.send(request, handler); }
        catch (InterruptedException interrupted) { Thread.currentThread().interrupt(); throw new java.io.InterruptedIOException("Interrupted"); }
        catch (IOException failure) { throw new RemoteMediaException("Remote store unreachable: " + failure.getClass().getSimpleName(), failure); }
    }

    private static final java.util.concurrent.ScheduledExecutorService WATCHDOG = java.util.concurrent.Executors.newSingleThreadScheduledExecutor(task -> {
        var thread = new Thread(task, "remote-media-watchdog");
        thread.setDaemon(true);
        return thread;
    });

    /**
     * HttpRequest.timeout only bounds the wait for response headers. This closes a body stream that makes no progress
     * within the idle limit so a stalled object store cannot hold a request thread (and its locks) forever.
     */
    static final class IdleTimeoutStream extends java.io.FilterInputStream {
        private final Duration idle;
        private volatile boolean expired;
        IdleTimeoutStream(InputStream in, Duration idle) { super(in); this.idle = idle; }

        private <T> T guarded(java.util.concurrent.Callable<T> read) throws IOException {
            var timer = WATCHDOG.schedule(() -> { expired = true; try { in.close(); } catch (IOException ignored) { } }, idle.toMillis(), java.util.concurrent.TimeUnit.MILLISECONDS);
            try { return read.call(); }
            catch (IOException failure) {
                if (expired) throw new RemoteMediaException("Remote store stalled (no data for " + idle.toSeconds() + "s)", 504);
                throw failure;
            } catch (RuntimeException failure) { throw failure; }
            catch (Exception impossible) { throw new IllegalStateException(impossible); }
            finally { timer.cancel(false); }
        }
        @Override public int read() throws IOException { return guarded(super::read); }
        @Override public int read(byte[] buffer, int offset, int length) throws IOException { return guarded(() -> super.read(buffer, offset, length)); }
        @Override public byte[] readAllBytes() throws IOException { return guarded(super::readAllBytes); }
    }

    private static byte[] sha256(byte[] bytes) {
        try { return MessageDigest.getInstance("SHA-256").digest(bytes); }
        catch (NoSuchAlgorithmException e) { throw new IllegalStateException(e); }
    }

    /** AWS Signature Version 4. Package-visible for the published test vector. */
    static final class SigV4 {
        private SigV4() {}
        static String query(SortedMap<String, String> parameters) {
            var parts = new ArrayList<String>();
            parameters.forEach((k, v) -> parts.add(encode(k) + "=" + encode(v)));
            return String.join("&", parts);
        }
        static String encode(String value) {
            return URLEncoder.encode(value, StandardCharsets.UTF_8).replace("+", "%20").replace("*", "%2A").replace("%7E", "~");
        }
        static String authorization(String keyId, String secret, String region, String service, String method, String path, String query,
                                    SortedMap<String, String> headers, String payloadHash, String stamp) {
            String date = stamp.substring(0, 8), scope = date + "/" + region + "/" + service + "/aws4_request";
            var canonicalHeaders = new StringBuilder();
            headers.forEach((name, value) -> canonicalHeaders.append(name).append(':').append(value.strip()).append('\n'));
            String signedHeaders = String.join(";", headers.keySet());
            String canonical = String.join("\n", method, path, query, canonicalHeaders.toString(), signedHeaders, payloadHash);
            String toSign = "AWS4-HMAC-SHA256\n" + stamp + "\n" + scope + "\n" + HexFormat.of().formatHex(sha256(canonical.getBytes(StandardCharsets.UTF_8)));
            byte[] key = hmac(("AWS4" + secret).getBytes(StandardCharsets.UTF_8), date);
            key = hmac(key, region); key = hmac(key, service); key = hmac(key, "aws4_request");
            String signature = HexFormat.of().formatHex(hmac(key, toSign));
            return "AWS4-HMAC-SHA256 Credential=" + keyId + "/" + scope + ", SignedHeaders=" + signedHeaders + ", Signature=" + signature;
        }
        private static byte[] hmac(byte[] key, String data) {
            try { var mac = Mac.getInstance("HmacSHA256"); mac.init(new SecretKeySpec(key, "HmacSHA256")); return mac.doFinal(data.getBytes(StandardCharsets.UTF_8)); }
            catch (java.security.GeneralSecurityException e) { throw new IllegalStateException(e); }
        }
    }
}
