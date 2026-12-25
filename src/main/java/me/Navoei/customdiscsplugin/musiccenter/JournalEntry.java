package me.Navoei.customdiscsplugin.musiccenter;

import java.util.List;
import java.util.Objects;
import java.util.UUID;

/**
 * Journal entry describing one prepared or completed item exchange.
 */
public record JournalEntry(
        UUID id,
        JournalOperationType operationType,
        JournalState state,
        UUID centerId,
        UUID playerId,
        Integer sourceSlot,
        Integer targetSlot,
        String error,
        long createdAt,
        long updatedAt,
        List<JournalItem> items
) {

    public JournalEntry {
        Objects.requireNonNull(id, "id");
        Objects.requireNonNull(operationType, "operationType");
        Objects.requireNonNull(state, "state");
        Objects.requireNonNull(centerId, "centerId");
        items = List.copyOf(Objects.requireNonNull(items, "items"));
    }
}
