package me.Navoei.customdiscsplugin.musiccenter.bukkit;

import org.bukkit.NamespacedKey;
import org.bukkit.block.Block;
import org.bukkit.persistence.PersistentDataType;
import org.bukkit.plugin.Plugin;

import java.util.Objects;
import java.util.Optional;
import java.util.UUID;

/**
 * Stores the music center instance UUID in the chunk persistent data container next to the block position. This ties
 * the world block to its database row without relying on tile entity data.
 */
public final class MusicCenterBlockMarker {

    private final Plugin plugin;

    public MusicCenterBlockMarker(Plugin plugin) {
        this.plugin = Objects.requireNonNull(plugin, "plugin");
    }

    public Optional<UUID> read(Block block) {
        Objects.requireNonNull(block, "block");
        String value = block.getChunk().getPersistentDataContainer().get(key(block), PersistentDataType.STRING);
        if (value == null || value.isBlank()) {
            return Optional.empty();
        }
        try {
            return Optional.of(UUID.fromString(value));
        } catch (IllegalArgumentException e) {
            return Optional.empty();
        }
    }

    public void write(Block block, UUID instanceId) {
        Objects.requireNonNull(block, "block");
        Objects.requireNonNull(instanceId, "instanceId");
        block.getChunk().getPersistentDataContainer().set(key(block), PersistentDataType.STRING, instanceId.toString());
    }

    public void clear(Block block, UUID expectedInstanceId) {
        Objects.requireNonNull(block, "block");
        Objects.requireNonNull(expectedInstanceId, "expectedInstanceId");
        Optional<UUID> current = read(block);
        if (current.isPresent() && current.get().equals(expectedInstanceId)) {
            block.getChunk().getPersistentDataContainer().remove(key(block));
        }
    }

    private NamespacedKey key(Block block) {
        int localX = block.getX() & 15;
        int localZ = block.getZ() & 15;
        return new NamespacedKey(plugin, "center_" + localX + "_" + block.getY() + "_" + localZ);
    }
}
