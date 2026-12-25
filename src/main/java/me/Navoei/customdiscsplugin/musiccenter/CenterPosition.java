package me.Navoei.customdiscsplugin.musiccenter;

import java.util.Objects;
import java.util.UUID;

/**
 * Unique position of a music center in a world.
 */
public record CenterPosition(UUID worldId, int x, int y, int z) {

    public CenterPosition {
        Objects.requireNonNull(worldId, "worldId");
    }

    public int chunkX() {
        return Math.floorDiv(x, 16);
    }

    public int chunkZ() {
        return Math.floorDiv(z, 16);
    }
}
