package dev.normalbias.api;

import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import com.fasterxml.jackson.databind.JsonNode;
import org.springframework.http.*;
import org.springframework.web.bind.annotation.*;
import java.io.*;
import java.net.URI;

@RestController
@RequestMapping("/api/tracks")
public class TrackController {
    private final TrackStore store;
    private final EmbeddedArtwork artwork;
    private final AlbumArtwork albums;
    public TrackController(TrackStore store, EmbeddedArtwork artwork, AlbumArtwork albums) { this.store = store; this.artwork = artwork; this.albums = albums; }

    @GetMapping("/{id}/artwork")
    public ResponseEntity<byte[]> artwork(@PathVariable String id, HttpServletRequest request) throws IOException {
        byte[] image = artwork.get(id);
        if (image == null) image = albums.get(id);
        if (image == null) return ResponseEntity.notFound().cacheControl(CacheControl.noStore()).build();
        String etag = "\"" + AlbumArtwork.hash(image) + "-art-v2\"";
        var response = ResponseEntity.ok().contentType(MediaType.IMAGE_PNG)
                .cacheControl(CacheControl.noCache().cachePrivate()).eTag(etag)
                .header("X-Content-Type-Options", "nosniff");
        if (etag.equals(request.getHeader("If-None-Match"))) {
            return ResponseEntity.status(304).eTag(etag).build();
        }
        return response.body(image);
    }

    @PostMapping(consumes = "audio/mpeg", produces = "application/json")
    public ResponseEntity<Track> upload(HttpServletRequest request,
                                      @RequestParam(defaultValue = "upload.mp3") String filename) throws IOException {
        var result = store.upload(request.getInputStream(), filename, request.getContentLengthLong());
        return ResponseEntity.status(result.created() ? 201 : 200)
                .location(URI.create("/api/tracks/" + result.track().id())).body(result.track());
    }

    @ExceptionHandler(StorageOperations.UploadFailedException.class)
    public ResponseEntity<?> uploadFailed(StorageOperations.UploadFailedException failure) {
        return ResponseEntity.status(HttpStatus.INTERNAL_SERVER_ERROR).cacheControl(CacheControl.noStore())
                .body(java.util.Map.of("status", 500, "code", "upload-integrity-failed",
                        "message", failure.getMessage(),
                        "_links", java.util.Map.of("api", AuthPolicy.link("/api", "GET"))));
    }

    @GetMapping
    public TrackPage list(@RequestParam(defaultValue = "0") int offset,
                            @RequestParam(defaultValue = "50") int limit,
                            @RequestParam(defaultValue = "") String q,
                            @RequestParam(required=false) String artist,
                            @RequestParam(required=false) String album,
                            @RequestParam(defaultValue="") String sort) {
        return store.list(offset, limit, q, artist, album, sort);
    }

    @GetMapping("/{id}")
    public Track get(@PathVariable String id) { return store.get(id); }

    @PatchMapping(value = "/{id}", consumes = "application/json")
    public Track edit(@PathVariable String id, @RequestBody JsonNode changes) {
        return store.edit(id, changes);
    }

    @DeleteMapping("/{id}")
    public ResponseEntity<Void> delete(@PathVariable String id) throws IOException {
        store.delete(id);
        return ResponseEntity.noContent().build();
    }

    @RequestMapping(value = "/{id}/audio", method = {RequestMethod.GET, RequestMethod.HEAD})
    public void audio(@PathVariable String id, HttpServletRequest request, HttpServletResponse response) throws IOException {
        try (var audio = store.openSource(id)) {
            Track track = audio.track();
            long size = track.sizeBytes();
            long start = 0, end = size - 1;
            String range = request.getHeader("Range");
            String etag = "\"" + track.id() + "\"";
            // If-Range with an unmatched validator requests the full immutable representation.
            if (request.getHeader("If-Range") != null && !etag.equals(request.getHeader("If-Range"))) range = null;
            boolean partial = false;
            if (range != null) {
                try {
                    if (!range.matches("bytes=[0-9]*-[0-9]*")) throw new IllegalArgumentException();
                    String[] bounds = range.substring(6).split("-", -1);
                    if (bounds[0].isEmpty()) {
                        long suffix = Long.parseLong(bounds[1]);
                        if (suffix <= 0) throw new IllegalArgumentException();
                        start = Math.max(0, size - suffix);
                    } else {
                        start = Long.parseLong(bounds[0]);
                        if (!bounds[1].isEmpty()) end = Math.min(end, Long.parseLong(bounds[1]));
                    }
                    if (start >= size || end < start) throw new IllegalArgumentException();
                } catch (IllegalArgumentException e) {
                    response.setHeader("Accept-Ranges", "bytes");
                    response.setHeader("ETag", etag);
                    response.setStatus(416);
                    response.setHeader("Content-Range", "bytes */" + size);
                    response.setContentLengthLong(0);
                    return;
                }
                partial = true;
            }
            // Verify and open before setting any success header so a missing/unreachable object yields a clean error response.
            audio.verify();
            boolean head = request.getMethod().equals("HEAD");
            try (InputStream body = head ? InputStream.nullInputStream() : audio.range(start, end)) {
                response.setHeader("Accept-Ranges", "bytes");
                response.setHeader("ETag", etag);
                if (partial) {
                    response.setStatus(206);
                    response.setHeader("Content-Range", "bytes " + start + "-" + end + "/" + size);
                }
                response.setContentType("audio/mpeg");
                response.setContentLengthLong(end - start + 1);
                if (head) return;
                OutputStream output = response.getOutputStream();
                byte[] buffer = new byte[65536];
                long remaining = end - start + 1;
                while (remaining > 0) {
                    int count = body.read(buffer, 0, (int) Math.min(buffer.length, remaining));
                    if (count < 0) throw new EOFException("Stored audio truncated");
                    output.write(buffer, 0, count);
                    remaining -= count;
                }
            }
        }
    }

    @ExceptionHandler(RemoteMedia.RemoteMediaException.class)
    public ResponseEntity<?> remoteUnavailable(RemoteMedia.RemoteMediaException failure, HttpServletResponse response) {
        // Drop success/range headers that a partially prepared audio response may already carry.
        if (!response.isCommitted()) for (String header : new String[] {"Content-Range", "Accept-Ranges", "ETag", "Content-Type", "Content-Length"}) response.setHeader(header, null);
        return ResponseEntity.status(HttpStatus.BAD_GATEWAY).cacheControl(CacheControl.noStore())
                .body(java.util.Map.of("status", 502, "code", "remote-storage-unavailable",
                        "message", "Remote media storage is unavailable; the operation was recorded for retry where applicable.",
                        "_links", java.util.Map.of("api", AuthPolicy.link("/api", "GET"))));
    }
}
