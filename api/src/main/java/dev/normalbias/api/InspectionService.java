package dev.normalbias.api;

import jakarta.annotation.PreDestroy;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import java.io.*;
import java.nio.channels.FileChannel;
import java.nio.file.*;
import java.time.Instant;
import java.util.*;
import java.util.concurrent.*;

/** Shared status/findings survive routing changes; an OS lease allows one scanner per library. */
@Service
public class InspectionService {
    private final StorageInspector inspector;
    private final Path directory;
    private final ExecutorService worker = Executors.newSingleThreadExecutor();
    public InspectionService(StorageInspector inspector) {
        this.inspector = inspector;
        directory = inspector.root().resolve("jobs/inspections");
        try { Files.createDirectories(directory); } catch (IOException e) { throw new UncheckedIOException(e); }
    }
    private LibraryLock manager() { return new LibraryLock(directory.resolve("manager.lock")); }
    private Path statusFile(UUID id) { return directory.resolve(id + ".json"); }
    private Path findingsFile(UUID id) { return directory.resolve(id + ".jsonl"); }
    private List<Status> all() {
        try (var paths = Files.list(directory)) {
            return paths.filter(p -> p.getFileName().toString().matches("[a-f0-9-]{36}\\.json"))
                    .map(p -> SharedJobs.read(p, Status.class)).sorted(Comparator.comparing(Status::startedAt)).toList();
        } catch (IOException e) { throw new UncheckedIOException(e); }
    }
    private SharedJobs.Lease claim() {
        try { return SharedJobs.claim(directory.resolve("worker.lock")); }
        catch (IOException e) { throw new UncheckedIOException(e); }
    }
    private void abandon() {
        for (Status old : all()) if (old.state().equals("RUNNING")) {
            SharedJobs.write(statusFile(old.id()), new Status(old.id(), old.mode(), "FAILED", old.startedAt(), Instant.now(),
                    old.snapshotTracks(), old.scannedTracks(), old.skippedChangedTracks(), old.total(), old.counts(), "Inspection owner stopped; start a new inspection"));
        }
    }
    public Status start(String mode) {
        if (!Set.of("quick", "full").contains(mode)) throw TrackStore.error(HttpStatus.BAD_REQUEST, "Mode must be quick or full");
        try (var coordination = manager()) {
            SharedJobs.Lease lease = claim();
            if (lease == null) throw TrackStore.error(HttpStatus.CONFLICT, "An inspection is already running");
            try {
                abandon();
                Run run = new Run(mode);
                SharedJobs.write(statusFile(run.id), run.status());
                var history = all();
                for (Status old : history.subList(0, Math.max(0, history.size() - 5))) {
                    Files.deleteIfExists(statusFile(old.id())); Files.deleteIfExists(findingsFile(old.id()));
                }
                worker.submit(() -> {
                    try (lease) {
                        String state = "COMPLETED", error = null;
                        try { inspector.inspect(mode.equals("full"), run); }
                        catch (Exception e) {
                            state = "FAILED"; error = e.getMessage() == null ? e.getClass().getSimpleName() : e.getMessage();
                        }
                        try (var completionCoordination = manager(); lease) {
                            run.finish(state, error);
                        }
                    } catch (IOException e) { throw new UncheckedIOException(e); }
                });
                return run.status();
            } catch (IOException | RuntimeException failure) {
                try { lease.close(); } catch (IOException e) { failure.addSuppressed(e); }
                if (failure instanceof IOException io) throw new UncheckedIOException(io);
                throw (RuntimeException) failure;
            }
        }
    }
    public Status status(UUID id) {
        try (var coordination = manager()) {
            try (var lease = claim()) { if (lease != null) abandon(); }
            catch (IOException e) { throw new UncheckedIOException(e); }
            if (!Files.exists(statusFile(id))) throw TrackStore.error(HttpStatus.NOT_FOUND, "Inspection not found");
            return SharedJobs.read(statusFile(id), Status.class);
        }
    }
    public Optional<Status> active() {
        try (var coordination = manager()) {
            try (var lease = claim()) { if (lease != null) abandon(); }
            catch (IOException e) { throw new UncheckedIOException(e); }
            return all().stream().filter(s -> s.state().equals("RUNNING")).findFirst();
        }
    }
    public Page findings(UUID id, int offset, int limit) {
        if (offset < 0 || limit < 1 || limit > 200) throw TrackStore.error(HttpStatus.BAD_REQUEST, "Invalid pagination");
        try (var coordination = manager()) {
            Status status = status(id);
            List<StorageInspector.Finding> findings = new ArrayList<>();
            if (Files.exists(findingsFile(id))) {
                try (var lines = Files.lines(findingsFile(id))) {
                    for (String line : lines.limit(status.total()).skip(offset).limit(limit).toList())
                        findings.add(SharedJobs.JSON.readValue(line, StorageInspector.Finding.class));
                } catch (IOException e) { throw new UncheckedIOException(e); }
            }
            return new Page(findings, offset, limit, status.total(), status.state());
        }
    }
    @PreDestroy public void close() {
        worker.shutdownNow();
        try { worker.awaitTermination(5, TimeUnit.SECONDS); }
        catch (InterruptedException e) { Thread.currentThread().interrupt(); }
    }
    public record Status(UUID id, String mode, String state, Instant startedAt, Instant completedAt,
                         long snapshotTracks, long scannedTracks, long skippedChangedTracks, long total,
                         Map<String, Long> counts, String error) {}
    public record Page(List<StorageInspector.Finding> items, int offset, int limit, long total, String state) {}
    private final class Run implements StorageInspector.Observer {
        final UUID id = UUID.randomUUID();
        final String mode;
        final Instant startedAt = Instant.now();
        final Map<String, Long> counts = new TreeMap<>();
        String state = "RUNNING", error;
        Instant completedAt;
        long snapshotTracks, scannedTracks, skippedChangedTracks, total, lastFlush;
        Run(String mode) { this.mode = mode; }
        public synchronized void snapshot(long tracks) { snapshotTracks = tracks; flush(true); }
        public synchronized void visited(boolean changed) { scannedTracks++; if (changed) skippedChangedTracks++; flush(false); }
        public synchronized void finding(StorageInspector.Finding finding) {
            try { Files.writeString(findingsFile(id), SharedJobs.JSON.writeValueAsString(finding) + "\n", StandardOpenOption.CREATE, StandardOpenOption.APPEND); }
            catch (IOException e) { throw new UncheckedIOException(e); }
            total++; counts.merge(finding.kind(), 1L, Long::sum); flush(false);
        }
        synchronized void finish(String state, String error) { this.state = state; this.error = error; completedAt = Instant.now(); flush(true); }
        private void flush(boolean force) {
            long now = System.nanoTime();
            if (force || now - lastFlush > TimeUnit.MILLISECONDS.toNanos(100)) {
                SharedJobs.write(statusFile(id), status()); lastFlush = now;
            }
        }
        synchronized Status status() { return new Status(id, mode, state, startedAt, completedAt, snapshotTracks, scannedTracks, skippedChangedTracks, total, Map.copyOf(counts), error); }
    }
}
