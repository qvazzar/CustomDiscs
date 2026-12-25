package me.Navoei.customdiscsplugin.musiccenter;

import java.util.Objects;

/**
 * One versioned SQLite schema migration.
 */
public record Migration(int version, String description, boolean foreignKeysOff, MigrationAction action) {

    public Migration {
        if (version <= 0) {
            throw new IllegalArgumentException("Migration version must be positive: " + version);
        }
        Objects.requireNonNull(description, "description");
        Objects.requireNonNull(action, "action");
    }
}
