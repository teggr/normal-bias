package dev.normalbias.api;

import org.junit.jupiter.api.*;
import org.junit.jupiter.api.io.TempDir;
import java.nio.file.*;
import static org.junit.jupiter.api.Assertions.*;

class DatabaseConfigurationTest {
    @TempDir Path root;
    @Test void productionConnectionsUseSharedLocalWalFullSyncAndForeignKeys() throws Exception {
        try(var directory=new StorageDirectory(root,true);
            var source=(com.zaxxer.hikari.HikariDataSource)new DatabaseConfiguration().dataSource(directory,"jdbc:sqlite:"+root.resolve("catalogue.sqlite"));
            var connection=source.getConnection();var statement=connection.createStatement()) {
            try(var row=statement.executeQuery("PRAGMA journal_mode")){assertTrue(row.next());assertEquals("wal",row.getString(1));}
            try(var row=statement.executeQuery("PRAGMA synchronous")){assertTrue(row.next());assertEquals(2,row.getInt(1));}
            try(var row=statement.executeQuery("PRAGMA foreign_keys")){assertTrue(row.next());assertEquals(1,row.getInt(1));}
            try(var row=statement.executeQuery("PRAGMA busy_timeout")){assertTrue(row.next());assertEquals(30000,row.getInt(1));}
        }
    }
    @Test void rejectsSeparateDatabaseAndNonemptyLibraryWithoutCatalogue() throws Exception {
        try(var directory=new StorageDirectory(root,true)) {
            var config=new DatabaseConfiguration();
            assertThrows(IllegalArgumentException.class,()->config.dataSource(directory,"jdbc:sqlite:"+root.resolve("different.sqlite")));
            Files.createDirectory(root.resolve("music"));
            assertThrows(IllegalArgumentException.class,()->config.dataSource(directory,"jdbc:sqlite:"+root.resolve("catalogue.sqlite")));
        }
    }
}
