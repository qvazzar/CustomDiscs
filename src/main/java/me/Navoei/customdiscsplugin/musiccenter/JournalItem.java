package me.Navoei.customdiscsplugin.musiccenter;

import java.util.Objects;
import java.util.UUID;

/**
 * Item captured by an exchange or destruction journal operation.
 */
public record JournalItem(
        UUID itemId,
        Integer slot,
        byte[] itemData
) {

    public JournalItem {
        Objects.requireNonNull(itemId, "itemId");
        Objects.requireNonNull(itemData, "itemData");
        itemData = itemData.clone();
    }

    @Override
    public byte[] itemData() {
        return itemData.clone();
    }
}
