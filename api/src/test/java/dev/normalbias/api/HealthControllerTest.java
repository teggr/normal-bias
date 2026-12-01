package dev.normalbias.api;

import org.junit.jupiter.api.Test;
import org.springframework.dao.DataAccessResourceFailureException;
import org.springframework.jdbc.core.JdbcTemplate;
import static org.junit.jupiter.api.Assertions.assertEquals;

class HealthControllerTest {
    @Test void unavailableDatabaseMakesReadinessFailWithoutDetails() {
        var unavailable = new JdbcTemplate() {
            @Override public <T> T queryForObject(String sql, Class<T> type) {
                throw new DataAccessResourceFailureException("private database details");
            }
        };
        var response = new HealthController(unavailable).up();
        assertEquals(503, response.getStatusCode().value());
        assertEquals(null, response.getBody());
    }
}
