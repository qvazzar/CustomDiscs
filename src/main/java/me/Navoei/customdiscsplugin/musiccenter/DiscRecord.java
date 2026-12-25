package me.Navoei.customdiscsplugin.musiccenter;

import java.util.Arrays;
import java.util.Objects;
import java.util.UUID;

/**
 * Disc stored in a music center slot. The bytes contain a complete serialized ItemStack.
 */
public record DiscRecord(
        UUID id,
        UUID centerId,
        int slot,
        byte[] itemData,
        long createdAt,
        long updatedAt
) {

    public DiscRecord {
        Objects.requireNonNull(id, "id");
        Objects.requireNonNull(centerId, "centerId");
        if (slot < 0 || slot >= MusicCenterRepository.SLOT_COUNT) {
            throw new IllegalArgumentException("slot out of range: " + slot);
        }
        Objects.requireNonNull(itemData, "itemData");
        itemData = itemData.clone();
    }

    @Override
    public byte[] itemData() {
        return itemData.clone();
    }
}
