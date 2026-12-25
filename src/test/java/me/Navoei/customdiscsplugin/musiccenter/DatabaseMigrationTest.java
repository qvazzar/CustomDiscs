package me.Navoei.customdiscsplugin.musiccenter;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.List;
import java.util.UUID;
import java.util.logging.Level;
import java.util.logging.Logger;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class DatabaseMigrationTest {

    @TempDir
    Path tempDir;

    private final Logger logger = quietLogger();

    @Test
    void migrate_emptyDatabase_setsLatestVersionAndTables() throws Exception {
        Path file = tempDir.resolve("empty.db");
        try (Connection connection = DriverManager.getConnection("jdbc:sqlite:" + file)) {
            int version = DatabaseMigrator.migrate(connection, SchemaMigrations.migrations(), logger);
            assertEquals(SchemaMigrations.LATEST_VERSION, version);
            assertEquals(version, DatabaseMigrator.readUserVersion(connection));
            assertTrue(tableExists(connection, "music_centers"));
            assertTrue(tableExists(connection, "music_discs"));
            assertTrue(tableExists(connection, "exchange_journal"));
            assertTrue(tableExists(connection, "exchange_journal_items"));
            assertTrue(tableExists(connection, "blocked_items"));
            assertTrue(tableExists(connection, "retired_items"));
        }
    }

    @Test
    void migrate_repeatedRun_keepsVersionAndData() throws Exception {
        Path file = tempDir.resolve("repeat.db");
        Logger localLogger = quietLogger();
        UUID centerId;
        try (MusicCenterDatabase database = MusicCenterDatabase.open(file, localLogger)) {
            MusicCenterRepository repository = new MusicCenterRepository(database, localLogger);
            CenterRecord center = repository.createActiveCenter(new CenterPosition(UUID.randomUUID(), 1, 2, 3));
            centerId = center.id();
        }
        try (MusicCenterDatabase database = MusicCenterDatabase.open(file, localLogger)) {
            MusicCenterRepository repository = new MusicCenterRepository(database, localLogger);
            assertTrue(repository.findCenterById(centerId).isPresent());
            database.query(connection -> {
                assertEquals(SchemaMigrations.LATEST_VERSION, DatabaseMigrator.readUserVersion(connection));
                return null;
            });
        }
    }

    @Test
    void migrate_failingMigration_rollsBackAndKeepsPreviousVersion() throws Exception {
        Path file = tempDir.resolve("fail.db");
        try (Connection connection = DriverManager.getConnection("jdbc:sqlite:" + file)) {
            Migration first = new Migration(1, "first", false, c ->
                    execute(c, "CREATE TABLE first_table (id INTEGER PRIMARY KEY)"));
            Migration second = new Migration(2, "second", false, c -> {
                execute(c, "CREATE TABLE second_table (id INTEGER PRIMARY KEY)");
                throw new SQLException("injected migration failure");
            });
            assertThrows(MusicCenterStorageException.class,
                    () -> DatabaseMigrator.migrate(connection, List.of(first, second), logger));
            assertEquals(1, DatabaseMigrator.readUserVersion(connection));
            assertTrue(tableExists(connection, "first_table"));
            assertFalse(tableExists(connection, "second_table"));
        }
    }

    @Test
    void migrate_nonIncreasingVersions_rejected() {
        Migration first = new Migration(1, "first", false, c -> execute(c, "SELECT 1"));
        Migration duplicate = new Migration(1, "duplicate", false, c -> execute(c, "SELECT 1"));
        Path file = tempDir.resolve("order.db");
        assertThrows(IllegalArgumentException.class, () -> {
            try (Connection connection = DriverManager.getConnection("jdbc:sqlite:" + file)) {
                DatabaseMigrator.migrate(connection, List.of(first, duplicate), logger);
            }
        });
    }

    private static void execute(Connection connection, String sql) throws SQLException {
        try (PreparedStatement statement = connection.prepareStatement(sql)) {
            statement.execute();
        }
    }

    private static boolean tableExists(Connection connection, String name) throws SQLException {
        try (PreparedStatement statement = connection.prepareStatement(
                "SELECT 1 FROM sqlite_master WHERE type = 'table' AND name = ?")) {
            statement.setString(1, name);
            try (ResultSet resultSet = statement.executeQuery()) {
                return resultSet.next();
            }
        }
    }

    private static Logger quietLogger() {
        Logger logger = Logger.getLogger("musiccenter-migration-test-" + UUID.randomUUID());
        logger.setUseParentHandlers(false);
        logger.setLevel(Level.OFF);
        return logger;
    }
}
