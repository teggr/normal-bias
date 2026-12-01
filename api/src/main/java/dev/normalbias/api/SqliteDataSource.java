package dev.normalbias.api;

import java.sql.*;
import org.sqlite.*;

/** Every connection has the same durability, contention and deterministic SQL functions. */
final class SqliteDataSource extends SQLiteDataSource {
    SqliteDataSource(String url) {
        super(configuration());
        setUrl(url);
    }
    private static SQLiteConfig configuration() {
        var config = new SQLiteConfig();
        config.enforceForeignKeys(true);
        config.setBusyTimeout(30000);
        config.setJournalMode(SQLiteConfig.JournalMode.WAL);
        config.setSynchronous(SQLiteConfig.SynchronousMode.FULL);
        config.setTransactionMode(SQLiteConfig.TransactionMode.IMMEDIATE);
        return config;
    }
    @Override public SQLiteConnection getConnection(String username, String password) throws SQLException {
        SQLiteConnection connection = super.getConnection(username, password);
        try {
            Function.create(connection, "NB_BROWSE_KEY", new Function() {
                @Override protected void xFunc() throws SQLException { result(BrowseOrder.sortKey(value_text(0))); }
            }, 1, Function.FLAG_DETERMINISTIC);
            Function.create(connection, "LOCATE", new Function() {
                @Override protected void xFunc() throws SQLException {
                    String needle = value_text(0), haystack = value_text(1);
                    result(needle == null || haystack == null ? 0 : haystack.indexOf(needle) + 1);
                }
            }, 2, Function.FLAG_DETERMINISTIC);
            Function.create(connection, "LOWER", new Function() {
                @Override protected void xFunc() throws SQLException {
                    String value=value_text(0); result(value==null?null:value.toLowerCase(java.util.Locale.ROOT));
                }
            }, 1, Function.FLAG_DETERMINISTIC);
            Function.create(connection, "NB_TIME_KEY", new Function() {
                @Override protected void xFunc() throws SQLException {
                    String value=value_text(0);
                    if(value==null) { result(); return; }
                    var time=TrackStore.parseTime(value).withOffsetSameInstant(java.time.ZoneOffset.UTC);
                    result(time.format(java.time.format.DateTimeFormatter.ofPattern("uuuu-MM-dd'T'HH:mm:ss.SSSSSSSSS'Z'")));
                }
            }, 1, Function.FLAG_DETERMINISTIC);
            return connection;
        } catch (SQLException failure) { connection.close(); throw failure; }
    }
}
