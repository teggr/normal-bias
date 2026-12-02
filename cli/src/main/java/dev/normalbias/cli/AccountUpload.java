package dev.normalbias.cli;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.io.*;
import java.net.URI;
import java.net.http.*;
import java.nio.file.Path;
import java.time.Duration;
import java.util.Map;

final class AccountUpload {
    private static final ObjectMapper JSON = new ObjectMapper();

    static int run(UploadCli uploader, Path directory, URI origin, String username, char[] password, PrintStream out) {
        String token = null;
        URI logout = null;
        int result = 1;
        boolean loginAttempted = false;
        String phase = "Service discovery";
        try (HttpClient client = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(10))
                .followRedirects(HttpClient.Redirect.NEVER).build()) {
            try {
                JsonNode discovery = request(client, HttpRequest.newBuilder(origin.resolve("/api"))
                        .timeout(Duration.ofSeconds(15)).GET().build());
                URI login = action(origin, discovery, "device-login", "POST");
                byte[] body = JSON.writeValueAsBytes(Map.of("username", username, "password", password));
                loginAttempted = true;
                JsonNode session;
                try {
                    phase = "Account sign-in";
                    session = request(client, HttpRequest.newBuilder(login).timeout(Duration.ofSeconds(15))
                            .header("Content-Type", "application/json").POST(HttpRequest.BodyPublishers.ofByteArray(body)).build());
                } catch (HttpFailure refused) {
                    if (refused.status >= 400 && refused.status < 500) loginAttempted = false;
                    throw refused;
                } finally { java.util.Arrays.fill(body, (byte) 0); }
                token = session.path("token").asText();
                if (!"Bearer".equals(session.path("tokenType").asText()) || !token.matches("[a-f0-9]{64}"))
                    throw new IOException("Invalid sign-in response");
                URI sessionUri = action(origin, session, "session", "GET");
                phase = "Authenticated session discovery";
                JsonNode authenticated = request(client, HttpRequest.newBuilder(sessionUri).timeout(Duration.ofSeconds(15))
                        .header("Authorization", "Bearer " + token).GET().build());
                logout = action(origin, authenticated, "logout", "DELETE");
                result = uploader.run(directory, origin, out, token);
            } catch (IOException failure) {
                if (phase.equals("Account sign-in") && failure instanceof HttpFailure refused && refused.status == 401)
                    out.println("Sign-in rejected (HTTP 401). Check your username and password for this service. No files were uploaded.");
                else if (phase.equals("Account sign-in") && failure instanceof HttpFailure refused && refused.status == 429)
                    out.println("Sign-in rate limited (HTTP 429). Wait before trying again. No files were uploaded.");
                else out.println(phase + " failed: " + message(failure));
            } catch (InterruptedException interrupted) {
                Thread.currentThread().interrupt();
                uploader.cancel();
                result = 130;
            } finally {
                if (token != null && logout != null) {
                    try {
                        request(client, HttpRequest.newBuilder(logout).timeout(Duration.ofSeconds(15))
                                .header("Authorization", "Bearer " + token).DELETE().build());
                    } catch (IOException failure) {
                        out.println("Could not sign out the temporary session: " + message(failure));
                        if (result == 0) result = 1;
                    } catch (InterruptedException interrupted) {
                        Thread.currentThread().interrupt();
                        out.println("Could not sign out the temporary session: interrupted");
                        if (result == 0) result = 1;
                    }
                } else if (loginAttempted && logout == null) {
                    out.println("If sign-in succeeded, its session may remain active; revoke it through account administration.");
                }
            }
        }
        return result;
    }

    private static JsonNode request(HttpClient client, HttpRequest request) throws IOException, InterruptedException {
        var response = client.send(request, HttpResponse.BodyHandlers.ofInputStream());
        try (var body = response.body()) {
            if (response.statusCode() != 200) throw new HttpFailure(response.statusCode());
            byte[] bytes = body.readNBytes(65537);
            if (bytes.length > 65536) throw new IOException("API response too large");
            JsonNode json = JSON.readTree(bytes);
            if (json == null || !json.isObject()) throw new IOException("Invalid API response");
            return json;
        }
    }

    private static final class HttpFailure extends IOException {
        private final int status;
        private HttpFailure(int status) {
            super("HTTP " + status);
            this.status = status;
        }
    }

    private static URI action(URI origin, JsonNode response, String relation, String method) throws IOException {
        JsonNode link = response.path("_links").path(relation);
        if (!method.equals(link.path("method").asText()) || !link.path("href").isTextual())
            throw new IOException("Missing " + relation + " action");
        try {
            URI target = origin.resolve(link.path("href").asText());
            if (!origin.getScheme().equals(target.getScheme()) || !origin.getHost().equals(target.getHost())
                    || origin.getPort() != target.getPort() || target.getRawUserInfo() != null
                    || target.getRawFragment() != null) throw new IOException("Untrusted " + relation + " action");
            return target;
        } catch (IllegalArgumentException invalid) {
            throw new IOException("Invalid " + relation + " action");
        }
    }

    private static String message(IOException failure) {
        return failure.getMessage() == null ? failure.getClass().getSimpleName() : failure.getMessage();
    }
}
