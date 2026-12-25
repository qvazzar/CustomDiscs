package me.Navoei.customdiscsplugin.musiccenter;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.SQLException;
import java.util.List;

/**
 * Versioned schema migrations of the music center library.
 */
public final class SchemaMigrations {

    public static final int LATEST_VERSION = 1;

    private SchemaMigrations() {
    }

    public static List<Migration> migrations() {
        return List.of(new Migration(1, "music center library, journal and blocked item tables", false,
                SchemaMigrations::createInitialSchema));
    }

    private static void createInitialSchema(Connection connection) throws SQLException {
        execute(connection, """
                CREATE TABLE music_centers (
                    id TEXT PRIMARY KEY NOT NULL,
                    world_id TEXT NOT NULL,
                    x INTEGER NOT NULL,
                    y INTEGER NOT NULL,
                    z INTEGER NOT NULL,
                    state_version INTEGER NOT NULL DEFAULT 0,
                    shuffle INTEGER NOT NULL DEFAULT 0,
                    repeat_mode TEXT NOT NULL DEFAULT 'OFF',
                    selected_disc_id TEXT,
                    status TEXT NOT NULL DEFAULT 'ACTIVE',
                    created_at INTEGER NOT NULL,
                    updated_at INTEGER NOT NULL
                )""");
        execute(connection, """
                CREATE UNIQUE INDEX idx_music_centers_active_position
                    ON music_centers(world_id, x, y, z)
                    WHERE status = 'ACTIVE'""");
        execute(connection, """
                CREATE INDEX idx_music_centers_active_chunk
                    ON music_centers(world_id, x, z)
                    WHERE status = 'ACTIVE'""");
        execute(connection, """
                CREATE TABLE music_discs (
                    id TEXT PRIMARY KEY NOT NULL,
                    center_id TEXT NOT NULL REFERENCES music_centers(id) ON DELETE CASCADE,
                    slot INTEGER NOT NULL CHECK (slot >= 0 AND slot < 36),
                    item_data BLOB NOT NULL,
                    created_at INTEGER NOT NULL,
                    updated_at INTEGER NOT NULL,
                    UNIQUE(center_id, slot)
                )""");
        execute(connection, "CREATE INDEX idx_music_discs_center_id ON music_discs(center_id)");
        execute(connection, """
                CREATE TABLE exchange_journal (
                    id TEXT PRIMARY KEY NOT NULL,
                    operation_type TEXT NOT NULL,
                    state TEXT NOT NULL,
                    center_id TEXT NOT NULL,
                    player_id TEXT,
                    source_slot INTEGER,
                    target_slot INTEGER,
                    error TEXT,
                    created_at INTEGER NOT NULL,
                    updated_at INTEGER NOT NULL
                )""");
        execute(connection, "CREATE INDEX idx_exchange_journal_state ON exchange_journal(state)");
        execute(connection, """
                CREATE TABLE exchange_journal_items (
                    journal_id TEXT NOT NULL REFERENCES exchange_journal(id) ON DELETE CASCADE,
                    item_id TEXT NOT NULL,
                    slot INTEGER,
                    item_data BLOB NOT NULL,
                    PRIMARY KEY(journal_id, item_id)
                )""");
        execute(connection, "CREATE INDEX idx_exchange_journal_items_item ON exchange_journal_items(item_id)");
        execute(connection, """
                CREATE TABLE blocked_items (
                    item_id TEXT PRIMARY KEY NOT NULL,
                    journal_id TEXT NOT NULL REFERENCES exchange_journal(id) ON DELETE CASCADE,
                    center_id TEXT,
                    reason TEXT NOT NULL,
                    created_at INTEGER NOT NULL
                )""");
        execute(connection, "CREATE INDEX idx_blocked_items_journal ON blocked_items(journal_id)");
        execute(connection, """
                CREATE TABLE retired_items (
                    item_id TEXT PRIMARY KEY NOT NULL,
                    journal_id TEXT NOT NULL,
                    reason TEXT NOT NULL,
                    created_at INTEGER NOT NULL
                )""");
    }

    private static void execute(Connection connection, String sql) throws SQLException {
        try (PreparedStatement statement = connection.prepareStatement(sql)) {
            statement.execute();
        }
    }
}
