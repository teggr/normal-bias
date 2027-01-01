package dev.normalbias.api;

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;

import java.io.IOException;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.*;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.function.Consumer;

/**
 * In-process S3 subset for tests: path-style PUT/HEAD/GET(Range)/DELETE and ListObjectsV2. Like S3 it rejects a body whose
 * SHA-256 differs from the signed x-amz-content-sha256 and any request whose SigV4 signature does not verify.
 * It only proves protocol behaviour; it is not B2.
 */
final class FakeS3 implements AutoCloseable {
    static final String KEY_ID = "synthetic-key-id", SECRET = "synthetic-application-key", BUCKET = "synthetic-bucket", REGION = "us-test-001";
    record Object(byte[] body, String sha256) {}
    record Call(String method, String key, String range, String query) {}

    final Map<String, Object> objects = new ConcurrentHashMap<>();
    final List<Call> calls = new CopyOnWriteArrayList<>();
    final Map<String, Integer> failures = new ConcurrentHashMap<>();
    /** Every stored version per key, like B2's version history: a delete without a version ID only hides the name. */
    final Map<String, List<Object>> history = new ConcurrentHashMap<>();
    final Map<String, Integer> hideMarkers = new ConcurrentHashMap<>();
    volatile boolean corruptPuts;
    final Set<String> rejectPutKeys = ConcurrentHashMap.newKeySet();
    volatile boolean flipPuts;
    volatile boolean ignoreDeletes;
    volatile long stallAfterBytes = -1, stallMillis;
    volatile boolean ignoreRange;
    volatile int pageSize = 1000;
    volatile Consumer<String> beforePut = key -> { };
    volatile Consumer<String> beforeDelete = key -> { };
    private final HttpServer server;

    FakeS3() throws IOException {
        server = HttpServer.create(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0);
        server.setExecutor(java.util.concurrent.Executors.newCachedThreadPool());
        server.createContext("/", this::handle);
        server.start();
    }

    URI endpoint() { return URI.create("http://127.0.0.1:" + server.getAddress().getPort()); }
    S3RemoteMedia client(java.time.Duration timeout) { return new S3RemoteMedia(endpoint(), REGION, BUCKET, KEY_ID, SECRET, "audio/", timeout); }
    S3RemoteMedia client() { return new S3RemoteMedia(endpoint(), REGION, BUCKET, KEY_ID, SECRET, "audio/", java.time.Duration.ofSeconds(10)); }
    void fail(String method, int times) { failures.put(method, times); }
    long count(String method) { return calls.stream().filter(c -> c.method().equals(method)).count(); }
    List<Call> gets() { return calls.stream().filter(c -> c.method().equals("GET") && c.key() != null).toList(); }
    static String key(String id) { return "audio/" + id + ".mp3"; }

    private void handle(HttpExchange exchange) throws IOException {
        try (exchange) {
            String method = exchange.getRequestMethod(), path = exchange.getRequestURI().getRawPath();
            byte[] body = exchange.getRequestBody().readAllBytes();
            String prefix = "/" + BUCKET + "/";
            String key = path.startsWith(prefix) ? path.substring(prefix.length()) : null;
            calls.add(new Call(method, key, exchange.getRequestHeaders().getFirst("Range"), exchange.getRequestURI().getRawQuery()));
            if (!authentic(exchange, body)) { reply(exchange, 403, new byte[0], Map.of()); return; }
            if (consume(method)) { reply(exchange, 500, new byte[0], Map.of()); return; }
            switch (method) {
                case "PUT" -> {
                    beforePut.accept(key);
                    if (rejectPutKeys.contains(key)) { reply(exchange, 500, new byte[0], Map.of()); return; }
                    String declared = exchange.getRequestHeaders().getFirst("x-amz-content-sha256");
                    if (!declared.equals(sha(body))) { reply(exchange, 400, "XAmzContentSHA256Mismatch".getBytes(StandardCharsets.UTF_8), Map.of()); return; }
                    byte[] stored = corruptPuts ? Arrays.copyOf(body, Math.max(0, body.length - 1)) : body;
                    if (flipPuts && stored.length > 0) { stored = stored.clone(); stored[stored.length / 2] ^= 1; } // same size, same metadata
                    var version = new Object(stored, exchange.getRequestHeaders().getFirst("x-amz-meta-nb-sha256"));
                    objects.put(key, version);
                    history.computeIfAbsent(key, k -> new CopyOnWriteArrayList<>()).add(version);
                    reply(exchange, 200, new byte[0], Map.of());
                }
                case "HEAD", "GET" -> {
                    if (key == null) { list(exchange); return; }
                    var object = objects.get(key);
                    if (object == null) { reply(exchange, 404, new byte[0], Map.of()); return; }
                    String range = exchange.getRequestHeaders().getFirst("Range");
                    var headers = new HashMap<String, String>();
                    if (object.sha256() != null) headers.put("x-amz-meta-nb-sha256", object.sha256());
                    if (method.equals("GET") && range != null && !ignoreRange) {
                        var bounds = range.substring(6).split("-");
                        long start = Long.parseLong(bounds[0]), end = Math.min(Long.parseLong(bounds[1]), object.body().length - 1);
                        headers.put("Content-Range", "bytes " + start + "-" + end + "/" + object.body().length);
                        reply(exchange, 206, Arrays.copyOfRange(object.body(), (int) start, (int) end + 1), headers);
                    } else reply(exchange, 200, object.body(), headers);
                }
                case "DELETE" -> {
                    beforeDelete.accept(key);
                    if (!ignoreDeletes && objects.remove(key) != null) hideMarkers.merge(key, 1, Integer::sum); // older versions stay in history
                    reply(exchange, 204, new byte[0], Map.of("x-amz-delete-marker", "true"));
                }
                default -> reply(exchange, 405, new byte[0], Map.of());
            }
        }
    }

    private boolean consume(String method) {
        boolean[] hit = {false};
        failures.computeIfPresent(method, (k, remaining) -> { hit[0] = true; return remaining > 1 ? remaining - 1 : null; });
        return hit[0];
    }

    private void list(HttpExchange exchange) throws IOException {
        var query = new TreeMap<String, String>();
        for (String pair : Optional.ofNullable(exchange.getRequestURI().getRawQuery()).orElse("").split("&")) {
            if (pair.isEmpty()) continue;
            var kv = pair.split("=", 2);
            query.put(java.net.URLDecoder.decode(kv[0], StandardCharsets.UTF_8), java.net.URLDecoder.decode(kv.length > 1 ? kv[1] : "", StandardCharsets.UTF_8));
        }
        String prefix = query.getOrDefault("prefix", ""), after = query.get("continuation-token");
        var keys = objects.keySet().stream().filter(k -> k.startsWith(prefix) && (after == null || k.compareTo(after) > 0)).sorted().toList();
        boolean truncated = keys.size() > pageSize;
        var page = keys.subList(0, Math.min(pageSize, keys.size()));
        var xml = new StringBuilder("<?xml version=\"1.0\"?><ListBucketResult>");
        xml.append("<IsTruncated>").append(truncated).append("</IsTruncated>");
        if (truncated) xml.append("<NextContinuationToken>").append(page.getLast()).append("</NextContinuationToken>");
        for (String k : page) xml.append("<Contents><Key>").append(k).append("</Key><Size>").append(objects.get(k).body().length).append("</Size></Contents>");
        reply(exchange, 200, xml.append("</ListBucketResult>").toString().getBytes(StandardCharsets.UTF_8), Map.of());
    }

    /**
     * Verifies SigV4 with an implementation written independently of the production signer: it rebuilds the canonical request
     * from the raw request line and the headers actually received, rather than calling S3RemoteMedia.SigV4.
     */
    private boolean authentic(HttpExchange exchange, byte[] body) {
        String header = exchange.getRequestHeaders().getFirst("Authorization");
        if (header == null || !header.startsWith("AWS4-HMAC-SHA256 Credential=" + KEY_ID + "/")) return false;
        try {
            String credential = header.split("Credential=")[1].split(",")[0];
            String signedList = header.split("SignedHeaders=")[1].split(",")[0];
            String signature = header.split("Signature=")[1];
            String[] scope = credential.split("/");
            if (scope.length != 5 || !scope[2].equals(REGION) || !scope[3].equals("s3") || !scope[4].equals("aws4_request")) return false;
            String stamp = exchange.getRequestHeaders().getFirst("x-amz-date");
            if (stamp == null || !stamp.startsWith(scope[1])) return false;
            var canonicalHeaders = new StringBuilder();
            for (String name : signedList.split(";")) {
                String value = name.equals("host") ? exchange.getRequestHeaders().getFirst("Host") : exchange.getRequestHeaders().getFirst(name);
                if (value == null) return false;
                canonicalHeaders.append(name).append(':').append(value.trim().replaceAll("\\s+", " ")).append('\n');
            }
            for (String required : List.of("host", "x-amz-content-sha256", "x-amz-date"))
                if (!Arrays.asList(signedList.split(";")).contains(required)) return false;
            String payload = exchange.getRequestHeaders().getFirst("x-amz-content-sha256");
            String rawQuery = Optional.ofNullable(exchange.getRequestURI().getRawQuery()).orElse("");
            var pairs = new ArrayList<String>();
            for (String pair : rawQuery.split("&")) if (!pair.isEmpty()) pairs.add(pair.contains("=") ? pair : pair + "=");
            Collections.sort(pairs);
            String canonical = String.join("\n", exchange.getRequestMethod(), exchange.getRequestURI().getRawPath(), String.join("&", pairs),
                    canonicalHeaders.toString(), signedList, payload);
            String toSign = "AWS4-HMAC-SHA256\n" + stamp + "\n" + String.join("/", scope[1], scope[2], scope[3], scope[4]) + "\n" + sha(canonical.getBytes(StandardCharsets.UTF_8));
            byte[] key = hmac(("AWS4" + SECRET).getBytes(StandardCharsets.UTF_8), scope[1]);
            key = hmac(key, scope[2]); key = hmac(key, scope[3]); key = hmac(key, "aws4_request");
            return HexFormat.of().formatHex(hmac(key, toSign)).equals(signature);
        } catch (RuntimeException malformed) { return false; }
    }

    static byte[] hmac(byte[] key, String data) {
        try {
            var mac = javax.crypto.Mac.getInstance("HmacSHA256");
            mac.init(new javax.crypto.spec.SecretKeySpec(key, "HmacSHA256"));
            return mac.doFinal(data.getBytes(StandardCharsets.UTF_8));
        } catch (java.security.GeneralSecurityException e) { throw new IllegalStateException(e); }
    }

    private void reply(HttpExchange exchange, int status, byte[] body, Map<String, String> headers) throws IOException {
        headers.forEach((k, v) -> exchange.getResponseHeaders().set(k, v));
        boolean head = exchange.getRequestMethod().equals("HEAD");
        if (head) exchange.getResponseHeaders().set("Content-Length", Integer.toString(body.length));
        exchange.sendResponseHeaders(status, head || body.length == 0 ? -1 : body.length);
        if (!head && body.length > 0) {
            long stall = stallAfterBytes;
            if (stall >= 0 && status / 100 == 2 && stall < body.length) {
                exchange.getResponseBody().write(body, 0, (int) stall);
                exchange.getResponseBody().flush();
                try { Thread.sleep(stallMillis); } catch (InterruptedException interrupted) { Thread.currentThread().interrupt(); }
                return;
            }
            exchange.getResponseBody().write(body);
        }
    }

    static String sha(byte[] bytes) {
        try { return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes)); }
        catch (java.security.NoSuchAlgorithmException e) { throw new IllegalStateException(e); }
    }

    @Override public void close() { server.stop(0); }
}
