package me.Navoei.customdiscsplugin.musiccenter;

import javax.annotation.Nullable;
import java.util.List;
import java.util.Objects;
import java.util.UUID;

/**
 * Read-only view of a music center playback session for commands and future menus.
 */
public record CenterPlaybackStatus(
        UUID centerId,
        boolean playing,
        @Nullable UUID currentDiscId,
        @Nullable String currentTitle,
        boolean vanillaTrack,
        boolean shuffle,
        RepeatMode repeatMode,
        long generation,
        List<UUID> order
) {
    public CenterPlaybackStatus {
        Objects.requireNonNull(centerId, "centerId");
        Objects.requireNonNull(repeatMode, "repeatMode");
        order = List.copyOf(Objects.requireNonNull(order, "order"));
    }
}
