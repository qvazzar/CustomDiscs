package me.Navoei.customdiscsplugin.musiccenter;

import javax.annotation.Nullable;
import java.util.Objects;
import java.util.UUID;

/**
 * Settings snapshot persisted for a music center when the queue selection or playback modes change.
 */
public record CenterPlaybackSettings(
        UUID centerId,
        boolean shuffle,
        RepeatMode repeatMode,
        @Nullable UUID selectedDiscId
) {
    public CenterPlaybackSettings {
        Objects.requireNonNull(centerId, "centerId");
        Objects.requireNonNull(repeatMode, "repeatMode");
    }
}
