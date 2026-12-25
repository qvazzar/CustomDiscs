package me.Navoei.customdiscsplugin.musiccenter;

import java.util.Objects;
import java.util.UUID;

/**
 * Persisted music center settings and identity.
 */
public record CenterRecord(
        UUID id,
        CenterPosition position,
        long stateVersion,
        boolean shuffle,
        RepeatMode repeatMode,
        UUID selectedDiscId,
        CenterStatus status,
        long createdAt,
        long updatedAt
) {

    public CenterRecord {
        Objects.requireNonNull(id, "id");
        Objects.requireNonNull(position, "position");
        Objects.requireNonNull(repeatMode, "repeatMode");
        Objects.requireNonNull(status, "status");
    }
}
