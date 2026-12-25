package me.Navoei.customdiscsplugin.musiccenter;

import java.sql.Connection;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.List;
import java.util.Objects;
import java.util.logging.Level;
import java.util.logging.Logger;

/**
 * Applies versioned migrations tracked by {@code PRAGMA user_version}.
 */
public final class DatabaseMigrator {

    private DatabaseMigrator() {
    }

    public static int migrate(Connection connection, List<Migration> migrations, Logger logger) {
        Objects.requireNonNull(connection, "connection");
        Objects.requireNonNull(migrations, "migrations");
        Objects.requireNonNull(logger, "logger");
        validateOrder(migrations);

        try {
            int currentVersion = readUserVersion(connection);
            for (Migration migration : migrations) {
                if (migration.version() <= currentVersion) {
                    continue;
                }
                applyMigration(connection, migration, logger);
                currentVersion = migration.version();
            }
            ensureForeignKeys(connection, logger);
            return currentVersion;
        } catch (SQLException e) {
            throw new MusicCenterStorageException("Failed to read or migrate music center database schema", e);
        }
    }

    private static void validateOrder(List<Migration> migrations) {
        int previous = 0;
        for (Migration migration : migrations) {
            Objects.requireNonNull(migration, "migration");
            if (migration.version() <= previous) {
                throw new IllegalArgumentException(
                        "Migration versions must increase strictly: " + previous + " -> " + migration.version());
            }
            previous = migration.version();
        }
    }

    public static int readUserVersion(Connection connection) throws SQLException {
        try (Statement statement = connection.createStatement();
             ResultSet resultSet = statement.executeQuery("PRAGMA user_version")) {
            return resultSet.next() ? resultSet.getInt(1) : 0;
        }
    }

    private static void applyMigration(Connection connection, Migration migration, Logger logger) throws SQLException {
        if (migration.foreignKeysOff()) {
            // PRAGMA foreign_keys does not work inside a transaction.
            try (Statement statement = connection.createStatement()) {
                statement.execute("PRAGMA foreign_keys = OFF");
            }
        }
        boolean previousAutoCommit = connection.getAutoCommit();
        connection.setAutoCommit(false);
        try {
            migration.action().apply(connection);
            try (Statement statement = connection.createStatement()) {
                statement.execute("PRAGMA user_version = " + migration.version());
            }
            connection.commit();
            logger.info("Applied music center database migration " + migration.version()
                    + ": " + migration.description());
        } catch (SQLException | RuntimeException e) {
            try {
                connection.rollback();
            } catch (SQLException rollbackError) {
                e.addSuppressed(rollbackError);
            }
            logger.log(Level.SEVERE, "Music center database migration " + migration.version()
                    + " (" + migration.description() + ") failed", e);
            throw new MusicCenterStorageException(
                    "Music center database migration " + migration.version() + " failed", e);
        } finally {
            connection.setAutoCommit(previousAutoCommit);
        }
    }

    private static void ensureForeignKeys(Connection connection, Logger logger) throws SQLException {
        try (Statement statement = connection.createStatement()) {
            statement.execute("PRAGMA foreign_keys = ON");
            try (ResultSet resultSet = statement.executeQuery("PRAGMA foreign_key_check")) {
                while (resultSet.next()) {
                    logger.severe("Music center database foreign key violation: table="
                            + resultSet.getString(1) + " rowid=" + resultSet.getLong(2)
                            + " parent=" + resultSet.getString(3));
                }
            }
        }
    }
}
