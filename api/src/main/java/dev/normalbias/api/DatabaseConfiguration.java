package dev.normalbias.api;

import javax.sql.DataSource;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.flyway.FlywayConfigurationCustomizer;
import org.springframework.context.annotation.*;

@Configuration
class DatabaseConfiguration {
    @Bean DataSource dataSource(StorageDirectory directory, @Value("${spring.datasource.url}") String url) throws java.io.IOException {
        if (!url.startsWith("jdbc:sqlite:")) throw new IllegalArgumentException("Only a local SQLite JDBC URL is supported");
        var requested=java.nio.file.Path.of(url.substring("jdbc:sqlite:".length())).toAbsolutePath().normalize();
        var database=directory.root().resolve("catalogue.sqlite");
        if (!requested.getParent().toRealPath().resolve(requested.getFileName()).equals(database))
            throw new IllegalArgumentException("SQLite must be catalogue.sqlite inside normalbias.data-dir so database and operation locks share one library");
        if (!java.nio.file.Files.exists(database)) {
            try (var contents=java.nio.file.Files.list(directory.root())) {
                if (contents.anyMatch(path -> {
                    String name=path.getFileName().toString();
                    return java.util.Set.of("music","artwork","jobs").contains(name) || name.endsWith(".db") || name.contains(".sqlite");
                }))
                    throw new IllegalArgumentException("SQLite catalogue missing in a nonempty library; choose a fresh data directory");
            }
        }
        var pool = new com.zaxxer.hikari.HikariDataSource();
        pool.setDataSource(new SqliteDataSource(url));
        pool.setMaximumPoolSize(4); pool.setMinimumIdle(1);
        return pool;
    }
    @Bean FlywayConfigurationCustomizer migrationLocations() {
        return config -> config.locations("classpath:db/sqlite");
    }
}
