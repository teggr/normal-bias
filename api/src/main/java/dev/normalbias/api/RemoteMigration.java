package dev.normalbias.api;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.sqlite.SQLiteConfig;

import java.io.BufferedWriter;
import java.io.IOException;
import java.io.InputStream;
import java.io.PrintStream;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.sql.Connection;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Duration;
import java.util.*;

/**
 * Operator tool that copies the audio of an existing local-mode library into the opt-in B2 bucket. It never writes to the
 * local library (SQLite is opened read-only, audio is only read), never deletes anything and never changes the storage mode.
 *
 * <p>The catalogue is not copied: b2 mode keeps using the same SQLite database, so track metadata is preserved in place.
 * What this tool provides is verified objects. Each object is uploaded only when absent, then its size, hash metadata and
 * SHA-256 (by reading the stored bytes back) are checked against the content ID. Every step is idempotent, so a run that
 * was interrupted is simply repeated.
 */
public final class RemoteMigration {
    enum Outcome { UPLOADED, REPLACED, ALREADY_PRESENT, WOULD_UPLOAD, PRESENT, UNCHECKED, MISMATCH, SOURCE_INVALID, BUSY, FAILED, NOT_ATTEMPTED }

    private static final int ABORT_AFTER_CONSECUTIVE_FAILURES = 5;

    record Options(Path dataDir, boolean execute, boolean replaceMismatched, Path report) {}

    record Summary(int total, Map<Outcome, Integer> counts, int blockers, boolean ready) {}

    private final Options options;
    private final RemoteMedia media;
    private final PrintStream out;

    RemoteMigration(Options options, RemoteMedia media, PrintStream out) {
        this.options = options;
        this.media = media;
        this.out = out;
    }

    public static void main(String[] args) {
        System.exit(run(args, System.getenv(), System.out, System.err));
    }

    static int run(String[] args, Map<String, String> env, PrintStream out, PrintStream err) {
        Options options;
        try { options = parse(args); }
        catch (IllegalArgumentException usage) {
            err.println("Error: " + usage.getMessage());
            err.println(USAGE);
            return 2;
        }
        RemoteMedia media = null;
        try {
            media = connect(env, !options.execute());
            return new RemoteMigration(options, media, out).migrate().ready() ? 0 : 1;
        } catch (IllegalArgumentException | IOException | SQLException failure) {
            err.println("Error: " + failure.getMessage());
            return failure instanceof IllegalArgumentException ? 2 : 1;
        }
    }

    static final String USAGE = """
            Usage: RemoteMigration --dry-run|--execute [--data-dir DIR] [--replace-mismatched] [--report FILE]
              --dry-run             preview only: reads the library and HEADs the bucket; uploads and downloads nothing
              --execute             upload missing audio and verify every object against its content ID
              --data-dir DIR        local library directory (default ./data); never modified
              --replace-mismatched  re-upload an existing object that fails verification (default: report it, leave it)
              --report FILE         write one JSON line per track (metadata and outcome); must be outside the library
            Remote settings come from the environment (the same names the service uses):
              NORMALBIAS_STORAGE_B2_ENDPOINT, _REGION, _BUCKET, _KEY_ID, _APPLICATION_KEY, optional _PREFIX, _TIMEOUT_SECONDS.
              With --dry-run and no endpoint set, only the local library is checked.
            The storage mode is never changed by this tool.""";

    static Options parse(String[] args) {
        Path dataDir = Path.of("./data");
        Boolean execute = null;
        boolean replace = false;
        Path report = null;
        for (int i = 0; i < args.length; i++) {
            switch (args[i]) {
                case "--dry-run" -> { if (execute != null) throw new IllegalArgumentException("Choose exactly one of --dry-run and --execute"); execute = false; }
                case "--execute" -> { if (execute != null) throw new IllegalArgumentException("Choose exactly one of --dry-run and --execute"); execute = true; }
                case "--replace-mismatched" -> replace = true;
                case "--data-dir" -> dataDir = Path.of(value(args, ++i, "--data-dir"));
                case "--report" -> report = Path.of(value(args, ++i, "--report"));
                default -> throw new IllegalArgumentException("Unknown argument: " + args[i]);
            }
        }
        if (execute == null) throw new IllegalArgumentException("Choose --dry-run (preview) or --execute (upload); there is no default");
        if (replace && !execute) throw new IllegalArgumentException("--replace-mismatched only applies with --execute");
        return new Options(dataDir, execute, replace, report);
    }

    private static String value(String[] args, int index, String name) {
        if (index >= args.length) throw new IllegalArgumentException(name + " needs a value");
        return args[index];
    }

    private static RemoteMedia connect(Map<String, String> env, boolean optional) {
        String endpoint = env.get("NORMALBIAS_STORAGE_B2_ENDPOINT");
        if (endpoint == null || endpoint.isBlank()) {
            if (optional) return null;
            throw new IllegalArgumentException("NORMALBIAS_STORAGE_B2_ENDPOINT is required (and the bucket, region, key ID and application key)");
        }
        String[] names = {"REGION", "BUCKET", "KEY_ID", "APPLICATION_KEY"};
        for (String name : names) {
            String value = env.get("NORMALBIAS_STORAGE_B2_" + name);
            if (value == null || value.isBlank()) throw new IllegalArgumentException("NORMALBIAS_STORAGE_B2_" + name + " is required");
        }
        return new S3RemoteMedia(URI.create(endpoint), env.get("NORMALBIAS_STORAGE_B2_REGION"), env.get("NORMALBIAS_STORAGE_B2_BUCKET"),
                env.get("NORMALBIAS_STORAGE_B2_KEY_ID"), env.get("NORMALBIAS_STORAGE_B2_APPLICATION_KEY"),
                env.getOrDefault("NORMALBIAS_STORAGE_B2_PREFIX", "audio/"),
                Duration.ofSeconds(Long.parseLong(env.getOrDefault("NORMALBIAS_STORAGE_B2_TIMEOUT_SECONDS", "120"))));
    }

    Summary migrate() throws IOException, SQLException {
        Path root = options.dataDir().toRealPath();
        Path music = root.resolve("music");
        if (options.report() != null && options.report().toAbsolutePath().normalize().startsWith(root.resolve("music")))
            throw new IllegalArgumentException("The report must not be written inside the library's music directory");
        var tracks = new ArrayList<Track>();
        int blockers = 0;
        try (Connection db = openReadOnly(root)) {
            try (var statement = db.createStatement(); ResultSet rows = statement.executeQuery("SELECT id, filename, title, artist, album, duration_ms, size_bytes, created_at, artwork_revision FROM tracks ORDER BY id")) {
                while (rows.next()) tracks.add(new Track(rows.getString("id"), rows.getString("filename"), rows.getString("title"), rows.getString("artist"),
                        rows.getString("album"), rows.getLong("duration_ms"), rows.getLong("size_bytes"), TrackStore.databaseTime(rows, "created_at"),
                        rows.getString("artwork_revision")));
            }
            for (String table : List.of("pending_uploads", "pending_deletions")) {
                int pending = count(db, table);
                if (pending > 0) {
                    blockers += pending;
                    out.printf("BLOCKER: %d row(s) in %s. Start the service in local mode so it replays them, then run this tool again.%n", pending, table);
                }
            }
        }
        out.printf("%s: %d track(s) in %s%n", options.execute() ? "EXECUTE" : "DRY RUN (nothing will be uploaded or downloaded)", tracks.size(), root);
        if (media == null) out.println("No remote endpoint configured: only the local library is checked.");

        var counts = new EnumMap<Outcome, Integer>(Outcome.class);
        var locks = options.execute() ? new RemoteIdLocks(root) : null;
        int failuresInARow = 0;
        try (BufferedWriter report = options.report() == null ? null : Files.newBufferedWriter(options.report(), StandardCharsets.UTF_8)) {
            int index = 0;
            for (Track track : tracks) {
                index++;
                Outcome outcome;
                String detail = "";
                if (failuresInARow >= ABORT_AFTER_CONSECUTIVE_FAILURES) {
                    outcome = Outcome.NOT_ATTEMPTED;
                    detail = "Stopped after " + ABORT_AFTER_CONSECUTIVE_FAILURES + " consecutive failures; run again";
                } else {
                    try {
                        var result = process(track, music, locks);
                        outcome = result.outcome();
                        detail = result.detail();
                    } catch (IOException | RuntimeException failure) {
                        outcome = Outcome.FAILED;
                        detail = String.valueOf(failure.getMessage());
                    }
                    failuresInARow = outcome == Outcome.FAILED ? failuresInARow + 1 : 0;
                }
                counts.merge(outcome, 1, Integer::sum);
                out.printf("[%d/%d] %s %-14s %s %s%s%n", index, tracks.size(), track.id().substring(0, 12), outcome, printable(track.title()),
                        size(track.sizeBytes()), detail.isEmpty() ? "" : " - " + printable(detail));
                if (report != null) writeReport(report, track, outcome, detail);
            }
        }
        boolean ready = blockers == 0 && Collections.disjoint(counts.keySet(), problems());
        out.println("Summary: " + (counts.isEmpty() ? "no tracks" : counts.toString()) + (blockers > 0 ? ", " + blockers + " blocker(s)" : ""));
        if (options.execute()) {
            out.println(ready ? "READY: every track's remote audio was verified against its content ID."
                    : "NOT READY: some tracks are not verified in the bucket; fix the reported problems and run --execute again.");
        } else {
            out.println(ready ? "Preview found no problems. Run with --execute to upload and verify." : "Preview found problems that need attention before --execute.");
        }
        out.println("Local files and the catalogue were not modified. The storage mode was not changed; switch it yourself, only after READY.");
        return new Summary(tracks.size(), counts, blockers, ready);
    }

    private static Set<Outcome> problems() {
        return EnumSet.of(Outcome.MISMATCH, Outcome.SOURCE_INVALID, Outcome.BUSY, Outcome.FAILED, Outcome.NOT_ATTEMPTED);
    }

    private record Result(Outcome outcome, String detail) {}

    private Result process(Track track, Path music, RemoteIdLocks locks) throws IOException {
        Path source = music.resolve(track.id() + ".mp3");
        String sourceProblem = sourceProblem(source, track);
        if (sourceProblem != null) return new Result(Outcome.SOURCE_INVALID, sourceProblem);
        if (!options.execute()) return preview(track);
        try (var guard = locks.tryAcquire(track.id())) {
            if (guard == null) return new Result(Outcome.BUSY, "Another operation on this track is in progress; run again");
            var head = media.head(track.id());
            if (head.isEmpty()) {
                media.put(track.id(), source, track.sizeBytes());
                String problem = verifyStored(track);
                return problem == null ? new Result(Outcome.UPLOADED, "") : new Result(Outcome.FAILED, "Uploaded but " + problem);
            }
            String problem = verifyStored(track);
            if (problem == null) return new Result(Outcome.ALREADY_PRESENT, "");
            if (!options.replaceMismatched()) return new Result(Outcome.MISMATCH, problem + "; left untouched (use --replace-mismatched)");
            media.put(track.id(), source, track.sizeBytes());
            problem = verifyStored(track);
            return problem == null ? new Result(Outcome.REPLACED, "") : new Result(Outcome.FAILED, "Replaced but " + problem);
        }
    }

    private Result preview(Track track) throws IOException {
        if (media == null) return new Result(Outcome.UNCHECKED, "");
        var head = media.head(track.id());
        if (head.isEmpty()) return new Result(Outcome.WOULD_UPLOAD, "");
        if (head.get().size() == track.sizeBytes() && track.id().equals(head.get().sha256())) return new Result(Outcome.PRESENT, "metadata matches; bytes are verified by --execute");
        return new Result(Outcome.MISMATCH, "Remote object has a different size or hash metadata; --execute needs --replace-mismatched");
    }

    /** The local file must be a regular file whose size and SHA-256 match the catalogue; a corrupt source is never uploaded. */
    private static String sourceProblem(Path source, Track track) throws IOException {
        var attributes = readAttributes(source);
        if (attributes == null) return "Local audio file is missing";
        if (!attributes.isRegularFile()) return "Local audio path is not a regular file";
        if (attributes.size() != track.sizeBytes()) return "Local file size differs from the catalogue";
        return track.id().equals(StorageOperations.sha256(source)) ? null : "Local file SHA-256 differs from its content ID";
    }

    private static java.nio.file.attribute.BasicFileAttributes readAttributes(Path file) throws IOException {
        try { return Files.readAttributes(file, java.nio.file.attribute.BasicFileAttributes.class, LinkOption.NOFOLLOW_LINKS); }
        catch (NoSuchFileException missing) { return null; }
    }

    /** Returns null when the stored object matches the content ID in size, hash metadata and actual bytes. */
    private String verifyStored(Track track) throws IOException {
        var info = media.head(track.id());
        if (info.isEmpty()) return "the object is not in the bucket";
        if (info.get().size() != track.sizeBytes()) return "the stored size differs from the catalogue";
        if (!track.id().equals(info.get().sha256())) return "the stored hash metadata is missing or differs";
        MessageDigest digest = sha256();
        long length = 0;
        try (InputStream input = media.read(track.id())) {
            byte[] buffer = new byte[65536];
            int count;
            while ((count = input.read(buffer)) != -1) { digest.update(buffer, 0, count); length += count; }
        }
        return length == track.sizeBytes() && track.id().equals(HexFormat.of().formatHex(digest.digest())) ? null : "the stored bytes differ from the content ID";
    }

    private static Connection openReadOnly(Path root) throws SQLException, IOException {
        Path database = root.resolve("catalogue.sqlite");
        if (!Files.isRegularFile(database)) throw new IOException("No catalogue.sqlite in " + root + "; is this a library directory?");
        var config = new SQLiteConfig();
        config.setReadOnly(true);
        config.setBusyTimeout(30000);
        Connection db = config.createConnection("jdbc:sqlite:" + database);
        try (var statement = db.createStatement(); ResultSet rows = statement.executeQuery("SELECT name FROM sqlite_master WHERE type='table' AND name='tracks'")) {
            if (!rows.next()) throw new IOException("The catalogue has no tracks table; start the service in local mode once to migrate it");
        } catch (SQLException | IOException failure) { db.close(); throw failure; }
        return db;
    }

    private static int count(Connection db, String table) throws SQLException {
        try (var statement = db.createStatement(); ResultSet rows = statement.executeQuery("SELECT COUNT(*) FROM " + table)) {
            return rows.next() ? rows.getInt(1) : 0;
        } catch (SQLException absent) {
            return 0; // older schema without the table
        }
    }

    private static final ObjectMapper JSON = new ObjectMapper();

    private static void writeReport(BufferedWriter report, Track track, Outcome outcome, String detail) throws IOException {
        var line = new LinkedHashMap<String, Object>();
        line.put("id", track.id());
        line.put("filename", track.filename());
        line.put("title", track.title());
        line.put("artist", track.artist());
        line.put("album", track.album());
        line.put("durationMs", track.durationMs());
        line.put("sizeBytes", track.sizeBytes());
        line.put("createdAt", track.createdAt().toString());
        line.put("outcome", outcome.name());
        line.put("detail", detail);
        report.write(JSON.writeValueAsString(line));
        report.newLine();
        report.flush();
    }

    private static String printable(String text) {
        if (text == null) return "";
        var clean = new StringBuilder();
        text.codePoints().limit(120).forEach(c -> clean.appendCodePoint(Character.isISOControl(c) ? '?' : c));
        return clean.toString();
    }

    private static String size(long bytes) {
        return bytes >= 1 << 20 ? String.format(Locale.ROOT, "%.1f MiB", bytes / 1048576.0) : String.format(Locale.ROOT, "%.1f KiB", bytes / 1024.0);
    }

    private static MessageDigest sha256() {
        try { return MessageDigest.getInstance("SHA-256"); }
        catch (NoSuchAlgorithmException e) { throw new IllegalStateException(e); }
    }
}
