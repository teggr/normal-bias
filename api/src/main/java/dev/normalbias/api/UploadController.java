package dev.normalbias.api;

import java.io.IOException;
import org.springframework.http.CacheControl;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

@RestController
public class UploadController {
    private final TrackStore store;

    public UploadController(TrackStore store) { this.store = store; }

    @GetMapping("/api/uploads/check")
    public ResponseEntity<Void> check(@RequestParam String sha256) throws IOException {
        return ResponseEntity.status(store.uploadPresent(sha256) ? 200 : 204)
                .cacheControl(CacheControl.noStore()).build();
    }
}
