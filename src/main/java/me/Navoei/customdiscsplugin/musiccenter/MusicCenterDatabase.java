package me.Navoei.customdiscsplugin.musiccenter;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.Objects;
import java.util.logging.Level;
import java.util.logging.Logger;

/**
 * Single-connection SQLite storage for the music center. All callers are expected to serialize access through the
 * database thread of the plugin; the internal lock also keeps direct use in tests safe.
 */
public final class MusicCenterDatabase implements AutoCloseable {

    private static final int BUSY_TIMEOUT_MS = 5000;

    private final Connection connection;
    private final Logger logger;
    private final Object lock = new Object();
    private boolean closed;

    private MusicCenterDatabase(Connection connection, Logger logger) {
        this.connection = connection;
        this.logger = logger;
    }

    public static MusicCenterDatabase open(Path databaseFile, Logger logger) {
        Objects.requireNonNull(databaseFile, "databaseFile");
        Objects.requireNonNull(logger, "logger");
        try {
            Path parent = databaseFile.toAbsolutePath().getParent();
            if (parent != null) {
                Files.createDirectories(parent);
            }
            loadDriver();
            Connection connection = DriverManager.getConnection("jdbc:sqlite:" + databaseFile.toAbsolutePath());
            configure(connection);
            try {
                DatabaseMigrator.migrate(connection, SchemaMigrations.migrations(), logger);
            } catch (RuntimeException e) {
                closeQuietly(connection);
                throw e;
            }
            return new MusicCenterDatabase(connection, logger);
        } catch (SQLException | IOException e) {
            throw new MusicCenterStorageException("Failed to open music center database " + databaseFile, e);
        }
    }

    private static void loadDriver() {
        try {
            Class.forName("org.sqlite.JDBC");
        } catch (ClassNotFoundException e) {
            throw new MusicCenterStorageException("SQLite JDBC driver is not available", e);
        }
    }

    private static void configure(Connection connection) throws SQLException {
        try (Statement statement = connection.createStatement()) {
            statement.execute("PRAGMA foreign_keys = ON");
            statement.execute("PRAGMA journal_mode = WAL");
            statement.execute("PRAGMA busy_timeout = " + BUSY_TIMEOUT_MS);
            statement.execute("PRAGMA synchronous = FULL");
        }
    }

    public <T> T query(SqlFunction<T> action) {
        Objects.requireNonNull(action, "action");
        synchronized (lock) {
            ensureOpen();
            try {
                return action.apply(connection);
            } catch (SQLException e) {
                throw new MusicCenterStorageException("Music center database query failed", e);
            }
        }
    }

    public <T> T inTransaction(SqlFunction<T> action) {
        Objects.requireNonNull(action, "action");
        synchronized (lock) {
            ensureOpen();
            boolean previousAutoCommit;
            try {
                previousAutoCommit = connection.getAutoCommit();
                connection.setAutoCommit(false);
            } catch (SQLException e) {
                throw new MusicCenterStorageException("Failed to start music center database transaction", e);
            }
            try {
                T result = action.apply(connection);
                connection.commit();
                return result;
            } catch (SQLException | RuntimeException e) {
                try {
                    connection.rollback();
                } catch (SQLException rollbackError) {
                    e.addSuppressed(rollbackError);
                }
                if (e instanceof MusicCenterStorageException || e instanceof ExchangeRejectedException) {
                    throw (RuntimeException) e;
                }
                throw new MusicCenterStorageException("Music center database transaction failed", e);
            } finally {
                try {
                    connection.setAutoCommit(previousAutoCommit);
                } catch (SQLException e) {
                    logger.log(Level.SEVERE, "Failed to restore auto-commit on music center database", e);
                }
            }
        }
    }

    public void inTransaction(SqlAction action) {
        Objects.requireNonNull(action, "action");
        inTransaction(connection -> {
            action.apply(connection);
            return null;
        });
    }

    private void ensureOpen() {
        if (closed) {
            throw new MusicCenterStorageException("Music center database is closed");
        }
    }

    @Override
    public void close() {
        synchronized (lock) {
            if (closed) {
                return;
            }
            closed = true;
            try (Statement statement = connection.createStatement()) {
                statement.execute("PRAGMA wal_checkpoint(TRUNCATE)");
            } catch (SQLException e) {
                logger.log(Level.FINE, "Music center database checkpoint failed on close", e);
            }
            closeQuietly(connection);
        }
    }

    private static void closeQuietly(Connection connection) {
        try {
            connection.close();
        } catch (SQLException ignored) {
            // Closing is best effort; the connection is discarded either way.
        }
    }

    @FunctionalInterface
    public interface SqlFunction<T> {
        T apply(Connection connection) throws SQLException;
    }

    @FunctionalInterface
    public interface SqlAction {
        void apply(Connection connection) throws SQLException;
    }
}
