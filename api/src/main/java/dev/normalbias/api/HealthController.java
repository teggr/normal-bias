package dev.normalbias.api;

import org.springframework.http.ResponseEntity;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RestController;

/** Minimal readiness probe; no catalogue, account or configuration details. */
@RestController
class HealthController {
    private final JdbcTemplate db;

    HealthController(JdbcTemplate db) { this.db = db; }

    @GetMapping("/up")
    ResponseEntity<Void> up() {
        try {
            return Integer.valueOf(1).equals(db.queryForObject("SELECT 1", Integer.class))
                    ? ResponseEntity.ok().build() : ResponseEntity.status(503).build();
        } catch (org.springframework.dao.DataAccessException unavailable) {
            return ResponseEntity.status(503).build();
        }
    }
}
