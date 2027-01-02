package dev.normalbias.api;

import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.json.JsonMapper;
import jakarta.annotation.PreDestroy;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionTemplate;
import java.io.*;
import java.nio.channels.FileChannel;
import java.nio.file.*;
import java.security.*;
import java.time.*;
import java.util.*;
import java.util.concurrent.*;
import static dev.normalbias.api.TrackStore.error;

/** Immutable artwork selection snapshots for background filling and compatible explicit API calls. */
@Service
public class AlbumArtwork {
    public record Selection(List<Track> items, int offset, int limit, long total, String warning) {}
    public record Start(List<String> trackIds) {}
    public record Accept(String candidateId, String revision) {}
    public record Result(String revision, List<String> trackIds) {}
    public record Status(String id, String state, String message, String revision, int tracks) {}
    public record Provenance(String revision, String provider, String releaseId, String sourceUrl,
                             OffsetDateTime acceptedAt, String imageHash, tools.jackson.databind.JsonNode evidence) {}
    public Provenance provenance(String trackId) {
        tracks.get(trackId);
        return db.query("SELECT s.* FROM album_members m JOIN album_selections s ON m.selection_id=s.id WHERE m.track_id=?",
                (row, index) -> {
                    try { return new Provenance(row.getString("id"), row.getString("provider"), row.getString("release_id"),
                            row.getString("source_url"), TrackStore.databaseTime(row, "accepted_at"), row.getString("image_hash"),
                            json.readTree(row.getString("evidence"))); }
                    catch (tools.jackson.core.JacksonException ex) { throw new IllegalStateException("Invalid stored artwork provenance", ex); }
                }, trackId).stream().findFirst().orElseThrow(() -> error(HttpStatus.NOT_FOUND, "No accepted cover"));
    }
    public record Candidates(List<AlbumProvider.Candidate> items, int offset, int limit, int total) {}
    private static final class Job {
        final String id;
        final List<String> ids;
        final String revision;
        final String evidence;
        final long created;
        volatile String state = "LOOKING_UP", message = "Looking for release editions…";
        volatile List<AlbumProvider.Candidate> candidates = List.of();
        final Map<String, byte[]> previews = new HashMap<>();
        Job(List<String> ids, String revision, String evidence) { this(UUID.randomUUID().toString(), ids, revision, evidence, System.currentTimeMillis()); }
        Job(String id, List<String> ids, String revision, String evidence, long created) { this.id=id; this.ids=ids; this.revision=revision; this.evidence=evidence; this.created=created; }
        Status status() { return new Status(id, state, message, revision, ids.size()); }
    }
    private final TrackStore tracks;
    private final JdbcTemplate db;
    private final TransactionTemplate tx;
    private final AlbumProvider provider;
    private final Path directory;
    private final Path jobDirectory;
    private record SavedJob(String id, List<String> ids, String revision, String evidence, long created,
                            String state, String message, List<AlbumProvider.Candidate> candidates, Map<String,byte[]> previews) {}
    private void save(Job job) {
        SharedJobs.write(jobDirectory.resolve(job.id + ".json"), new SavedJob(job.id,job.ids,job.revision,job.evidence,job.created,job.state,job.message,job.candidates,job.previews));
    }
    private LibraryLock jobLock(String id) {
        if (id == null || !id.matches("[a-f0-9-]{36}")) throw error(HttpStatus.GONE, "Lookup expired; start again");
        return new LibraryLock(jobDirectory.resolve("job-" + id.substring(0,2) + ".lock"));
    }
    private final ExecutorService worker = Executors.newSingleThreadExecutor();
    private final ObjectMapper json = JsonMapper.builder().findAndAddModules().build();

    public AlbumArtwork(TrackStore tracks, JdbcTemplate db, TransactionTemplate tx, AlbumProvider provider,
                        StorageDirectory storage) throws IOException {
        this.tracks = tracks; this.db = db; this.tx = tx; this.provider = provider;
        directory = storage.root().resolve("artwork");
        jobDirectory = storage.root().resolve("jobs/artwork");
        Files.createDirectories(jobDirectory);
        Files.createDirectories(directory);
        // The durable normalized image is also the recovery source. Never expose a half-file.
        try (var coordination = tracks.coordinate()) {
            db.query("SELECT hash, image FROM artwork_assets", row -> {
                try { publish(row.getString(1), row.getBytes(2)); }
                catch (IOException ex) { throw new java.io.UncheckedIOException(ex); }
            });
        }
    }
    @PreDestroy void stop() { worker.shutdownNow(); }

    public Selection suggestions(String trackId, int offset, int limit) {
        page(offset, limit);
        try (var coordination = tracks.coordinate()) {
            Track seed = tracks.get(trackId);
            if (seed.artist() == null || seed.album() == null) return new Selection(offset == 0 ? List.of(seed) : List.of(),
                    offset, limit, 1, "Missing artist or album: only this track is suggested. Edition is unknown.");
            String where = " FROM tracks WHERE LOWER(TRIM(artist)) = LOWER(TRIM(?)) AND LOWER(TRIM(album)) = LOWER(TRIM(?))";
            long total = db.queryForObject("SELECT COUNT(*)" + where, Long.class, seed.artist(), seed.album());
            return new Selection(db.query("SELECT *" + where + " ORDER BY NB_TIME_KEY(created_at), id LIMIT ? OFFSET ?", TrackStore.ROW,
                    seed.artist(), seed.album(), limit, offset), offset, limit, total,
                    "Artist and album tags are only a grouping hint. Edition, year, disc order and compilation identity are unverified. Uncheck unrelated tracks; embedded covers are preserved.");
        }
    }
    private static boolean same(String a, String b) { return a == null ? b == null : b != null && a.strip().equalsIgnoreCase(b.strip()); }
    private static void page(int offset, int limit) {
        if (offset < 0 || limit < 1 || limit > 200) throw error(HttpStatus.BAD_REQUEST, "Invalid pagination");
    }
    private String evidence(List<String> ids) {
        try {
            var evidence = new ArrayList<Object>();
            for (String id : ids) {
                Track t = tracks.get(id);
                evidence.add(List.of(t, db.queryForMap("SELECT metadata_revision, artwork_revision FROM tracks WHERE id = ?", id)));
            }
            return json.writeValueAsString(evidence);
        } catch (tools.jackson.core.JacksonException ex) { throw new IllegalStateException(ex); }
    }
    static String hash(byte[] bytes) {
        try { return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes)); }
        catch (NoSuchAlgorithmException ex) { throw new IllegalStateException(ex); }
    }
    private static String revision(String evidence) { return hash(evidence.getBytes(java.nio.charset.StandardCharsets.UTF_8)); }

    public Status start(Start request) {
        try (var manager = new LibraryLock(jobDirectory.resolve("manager.lock"))) {
            SharedJobs.Lease lease;
            try { lease = SharedJobs.claim(jobDirectory.resolve("worker.lock")); }
            catch (IOException failure) { throw new UncheckedIOException(failure); }
            if (lease == null) throw error(HttpStatus.CONFLICT, "A lookup is already active");
            boolean submitted = false;
            try {
                if (request.trackIds() == null || request.trackIds().isEmpty() || request.trackIds().size() > 200
                        || request.trackIds().stream().anyMatch(Objects::isNull)) throw error(HttpStatus.BAD_REQUEST, "Select 1–200 tracks");
                List<String> ids = request.trackIds().stream().distinct().sorted().toList();
                Job job;
                Track seed;
                try (var coordination = tracks.coordinate()) {
                    seed = tracks.get(ids.getFirst());
                    // Inconsistent tags require separate lookups; never infer compilation membership.
                    if (seed.album() == null) throw error(HttpStatus.UNPROCESSABLE_ENTITY, "Album title is missing; edit catalogue metadata first");
                    for (String id : ids) {
                        Track t = tracks.get(id);
                        if (!same(seed.album(), t.album()) || !same(seed.artist(), t.artist()))
                            throw error(HttpStatus.UNPROCESSABLE_ENTITY, "Inconsistent tags: match separately");
                    }
                    String evidence = evidence(ids);
                    job = new Job(ids, revision(evidence), evidence);
                }
                try (var paths = Files.list(jobDirectory)) {
                    var saved = paths.filter(path -> path.toString().endsWith(".json")).sorted(Comparator.comparingLong(path -> path.toFile().lastModified())).toList();
                    for (int i=0; i<saved.size(); i++) {
                        Path path=saved.get(i);
                        if (i<saved.size()-19 || System.currentTimeMillis()-path.toFile().lastModified()>15*60_000) {
                            String id=path.getFileName().toString().replace(".json", "");
                            try (var eviction=jobLock(id)) { Files.deleteIfExists(path); }
                        }
                    }
                } catch (IOException failure) { throw new UncheckedIOException(failure); }
                save(job);
                String artist = seed.artist(), album = seed.album();
                worker.submit(() -> {
                    try {
                        job.candidates = List.copyOf(provider.search(artist, album));
                        job.state = job.candidates.isEmpty() ? "NO_MATCH" : "READY";
                        job.message = job.candidates.isEmpty() ? "No matching releases. Retry later or correct the tags." :
                                "Choose an edition explicitly. Track order, year and durations have not been verified.";
                    } catch (Exception ex) {
                        org.slf4j.LoggerFactory.getLogger(AlbumArtwork.class).warn("Album provider lookup failed: {}", ex.toString());
                        if (ex instanceof InterruptedException) Thread.currentThread().interrupt();
                        job.state = "FAILED";
                        job.message = "Provider unavailable or throttled. Your artwork is unchanged; retry later.";
                    } finally {
                        try { save(job); } finally { try { lease.close(); } catch (IOException failure) { throw new UncheckedIOException(failure); } }
                    }
                });
                submitted = true;
                return job.status();
            } finally { if (!submitted) try { lease.close(); } catch (IOException failure) { throw new UncheckedIOException(failure); } }
        }
    }
    private Job job(String id) {
        if (id == null || !id.matches("[a-f0-9-]{36}") || !Files.exists(jobDirectory.resolve(id+".json"))) throw error(HttpStatus.GONE, "Lookup expired; start again");
        SavedJob saved = SharedJobs.read(jobDirectory.resolve(id+".json"), SavedJob.class);
        if (System.currentTimeMillis()-saved.created()>15*60_000) throw error(HttpStatus.GONE, "Lookup expired; start again");
        Job job = new Job(saved.id(),saved.ids(),saved.revision(),saved.evidence(),saved.created());
        job.state=saved.state(); job.message=saved.message(); job.candidates=saved.candidates(); job.previews.putAll(saved.previews());
        if (job.state.equals("LOOKING_UP")) {
            try (var lease = SharedJobs.claim(jobDirectory.resolve("worker.lock"))) {
                if (lease != null && !SharedJobs.read(jobDirectory.resolve(id+".json"), SavedJob.class).state().equals("LOOKING_UP")) return job(id);
                if (lease != null) { job.state="FAILED"; job.message="Lookup owner stopped; start again"; save(job); }
            } catch (IOException failure) { throw new UncheckedIOException(failure); }
        }
        return job;
    }
    public Status status(String id) { try (var coordination=jobLock(id)) { return job(id).status(); } }
    public Candidates candidates(String id, int offset, int limit) {
        page(offset, limit);
        try (var coordination=jobLock(id)) {
            var list = job(id).candidates;
            return new Candidates(list.stream().skip(offset).limit(limit).toList(), offset, limit, list.size());
        }
    }
    public byte[] preview(String id, String candidateId) throws IOException, InterruptedException {
        try (var coordination = jobLock(id)) {
            Job job = job(id);
            if (job.candidates.stream().noneMatch(c -> c.id().equals(candidateId))) throw error(HttpStatus.NOT_FOUND, "Candidate not found");
            synchronized (job) {
                if (!job.previews.containsKey(candidateId)) job.previews.put(candidateId, provider.cover(candidateId));
                save(job);
                return job.previews.get(candidateId);
            }
        }
    }
    public Result accept(String id, Accept request) throws IOException {
        try (var coordination = jobLock(id)) {
            return persist(job(id), request, "explicit selection");
        }
    }

    public long artworkVersion() {
        return db.queryForObject("SELECT revision FROM artwork_version WHERE id=1", Long.class);
    }

    /** Called only by the background worker; provider I/O never holds the catalogue monitor. */
    boolean fillMissing(List<String> ids, int albumTrackCount) throws IOException, InterruptedException {
        Job job;
        Track seed;
        try (var coordination = tracks.coordinate()) {
            seed = tracks.get(ids.getFirst());
            for (String id : ids) {
                Track track = tracks.get(id);
                if (!same(seed.artist(), track.artist()) || !same(seed.album(), track.album()))
                    throw error(HttpStatus.CONFLICT, "Album tags changed during background lookup");
                if (get(id) != null) throw error(HttpStatus.CONFLICT, "Artwork already filled");
            }
            String snapshot = evidence(ids);
            job = new Job(ids, revision(snapshot), snapshot);
        }
        if (matchText(seed.artist()).isEmpty() || matchText(seed.album()).isEmpty()) return false;
        var exact = provider.search(seed.artist(), seed.album()).stream()
                .filter(c -> matchText(seed.artist()).equals(matchText(c.artist()))
                        && matchText(seed.album()).equals(matchText(c.title())))
                .sorted(Comparator.comparingInt(c -> c.trackCount() == albumTrackCount ? 0 : 1))
                .toList();
        // A same-name single/promo is not an ambiguity when full-album track counts distinguish it.
        if (exact.stream().anyMatch(c -> c.trackCount() == albumTrackCount))
            exact = exact.stream().filter(c -> c.trackCount() == albumTrackCount).toList();
        // Same-name albums in different release groups are ambiguous. Keep the fallback sleeve.
        if (exact.stream().map(AlbumProvider.Candidate::groupId).filter(s -> s != null && !s.isBlank())
                .distinct().count() > 1) return false;
        job.candidates = exact;
        for (var candidate : exact.stream().limit(3).toList()) {
            byte[] image = provider.cover(candidate.id());
            if (image == null) continue;
            job.previews.put(candidate.id(), image);
            persist(job, new Accept(candidate.id(), job.revision),
                    "automatic background fill: exact normalized artist/album; prefer matching track count, then provider order; edition unverified");
            return true;
        }
        return false;
    }

    private static String matchText(String value) {
        return value == null ? "" : java.text.Normalizer.normalize(value, java.text.Normalizer.Form.NFKC)
                .toLowerCase(Locale.ROOT).replaceAll("[^\\p{L}\\p{N}]", "");
    }

    private Result persist(Job job, Accept request, String decision) throws IOException {
        if (request.candidateId() == null || job.candidates.stream().noneMatch(c -> c.id().equals(request.candidateId())))
            throw error(HttpStatus.BAD_REQUEST, "Invalid candidate");
        byte[] bytes;
        synchronized (job) { bytes = job.previews.get(request.candidateId()); }
        if (bytes == null) throw error(HttpStatus.CONFLICT, "Preview a valid cover before accepting it");
        // Check again at commit; no provider or image decoding under the catalogue monitor.
        String imageHash = hash(bytes);
        try (var publication = tracks.coordinate()) {
            db.update("INSERT INTO artwork_assets(hash,image) VALUES (?,?) ON CONFLICT(hash) DO NOTHING", imageHash, bytes);
            publish(imageHash, bytes);
            try (var coordination = tracks.coordinate()) {
                String fresh;
                try { fresh = revision(evidence(job.ids)); }
                catch (org.springframework.web.server.ResponseStatusException deleted) { throw error(HttpStatus.CONFLICT, "Tracks changed; match again"); }
                if (!job.revision.equals(request.revision()) || !fresh.equals(job.revision))
                    throw error(HttpStatus.CONFLICT, "Tracks or artwork changed; match again");
                String selection = UUID.randomUUID().toString();
                String acceptedEvidence = json.writeValueAsString(Map.of("catalogueSnapshot", job.evidence,
                        "decision", decision,
                        "release", job.candidates.stream().filter(c -> c.id().equals(request.candidateId())).findFirst().orElseThrow(),
                        "limitations", "Catalogue-only evidence; year, disc order, track list and durations not compared"));
                tx.executeWithoutResult(ignored -> {
                    db.update("INSERT INTO album_selections VALUES (?, ?, ?, ?, ?, ?, ?)", selection,
                            "MusicBrainz / Cover Art Archive", request.candidateId(),
                            "https://coverartarchive.org/release/" + request.candidateId() + "/front-500",
                            OffsetDateTime.now(ZoneOffset.UTC), imageHash, acceptedEvidence);
                    for (String trackId : job.ids) {
                        db.update("INSERT INTO album_members(track_id,selection_id) VALUES (?,?) ON CONFLICT(track_id) DO UPDATE SET selection_id=excluded.selection_id", trackId, selection);
                        db.update("UPDATE tracks SET artwork_revision = ? WHERE id = ?", selection, trackId);
                    }
                    db.update("UPDATE artwork_version SET revision=revision+1 WHERE id=1");
                });
                job.state = "ACCEPTED"; job.message = "Cover accepted. Embedded images remain in use where present.";
                if (Files.exists(jobDirectory.resolve(job.id+".json"))) save(job);
                return new Result(selection, job.ids);
            }
        }
    }
    private void publish(String hash, byte[] bytes) throws IOException {
        Path target = directory.resolve(hash + ".png");
        if (Files.exists(target) && hash(Files.readAllBytes(target)).equals(hash)) return;
        Path temp = Files.createTempFile(directory, "cover-", ".part");
        try {
            Files.write(temp, bytes);
            try (var channel = FileChannel.open(temp, StandardOpenOption.WRITE)) { channel.force(true); }
            Files.move(temp, target, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
        } finally { Files.deleteIfExists(temp); }
    }
    public byte[] get(String trackId) throws IOException {
        var hashes = db.queryForList("SELECT s.image_hash FROM album_members m JOIN album_selections s ON m.selection_id=s.id WHERE m.track_id=?", String.class, trackId);
        return hashes.isEmpty() ? null : Files.readAllBytes(directory.resolve(hashes.getFirst() + ".png"));
    }
}
