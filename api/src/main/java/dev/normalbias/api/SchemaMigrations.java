package dev.normalbias.api;

import org.flywaydb.core.Flyway;
import java.sql.*;

/** Called under the shared-library operation lock before recovery/readiness. */
final class SchemaMigrations {
    private SchemaMigrations() {}
    static void migrate(Flyway flyway) {
        flyway.migrate();
        try (Connection connection=flyway.getConfiguration().getDataSource().getConnection();
             var statement=connection.createStatement();
             var result=statement.executeQuery("SELECT version FROM storage_contract WHERE id=1")) {
            if (!result.next() || result.getInt(1)!=1) throw new IllegalStateException("Incompatible storage contract; refusing overlap");
        } catch(SQLException failure) { throw new IllegalStateException("Cannot verify storage contract",failure); }
    }
}
