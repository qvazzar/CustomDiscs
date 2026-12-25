package me.Navoei.customdiscsplugin.musiccenter.bukkit;

import java.util.Objects;

import org.bukkit.inventory.ItemStack;

/**
 * Converts complete ItemStacks to and from the byte snapshots stored in SQLite. Must be called on the game thread.
 */
public final class MusicCenterItemCodec {

    private MusicCenterItemCodec() {
    }

    public static byte[] serialize(ItemStack itemStack) {
        Objects.requireNonNull(itemStack, "itemStack");
        return itemStack.serializeAsBytes();
    }

    public static ItemStack deserialize(byte[] data) {
        Objects.requireNonNull(data, "data");
        if (data.length == 0) {
            throw new IllegalArgumentException("Empty music center item snapshot");
        }
        return ItemStack.deserializeBytes(data);
    }
}
