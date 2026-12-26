package me.Navoei.customdiscsplugin.musiccenter.bukkit;

import me.Navoei.customdiscsplugin.musiccenter.CenterPosition;

import net.kyori.adventure.text.Component;

import org.bukkit.Bukkit;
import org.bukkit.Location;
import org.bukkit.inventory.Inventory;
import org.bukkit.inventory.InventoryHolder;

import java.util.HashMap;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * Virtual 45-slot music center menu. The top inventory mirrors the SQLite library while real cursor movement and
 * lower player inventory movement are coordinated by {@link MusicCenterMenuManager}. Service items never leave the
 * top inventory.
 */
public final class MusicCenterMenu implements InventoryHolder {

    static final int MENU_SIZE = 45;
    static final int LIBRARY_START = 0;
    static final int LIBRARY_END = 36;
    static final int CONTROL_SHUFFLE = 37;
    static final int CONTROL_PREVIOUS = 39;
    static final int CONTROL_PLAY = 40;
    static final int CONTROL_NEXT = 41;
    static final int CONTROL_REPEAT = 43;

    record HeldDisc(int slot, UUID discId, byte[] itemData) {
        HeldDisc {
            Objects.requireNonNull(discId, "discId");
            Objects.requireNonNull(itemData, "itemData");
            itemData = itemData.clone();
        }

        @Override
        public byte[] itemData() {
            return itemData.clone();
        }
    }

    record PendingInsert(UUID journalId, int slot, byte[] itemData) {
        PendingInsert {
            Objects.requireNonNull(journalId, "journalId");
            Objects.requireNonNull(itemData, "itemData");
            itemData = itemData.clone();
        }

        @Override
        public byte[] itemData() {
            return itemData.clone();
        }
    }

    private final UUID viewerId;
    private final UUID centerId;
    private final CenterPosition position;
    private final Location centerLocation;
    private final Inventory inventory;
    private final AtomicBoolean busy = new AtomicBoolean(false);
    private final Map<Integer, UUID> renderedDiscIds = new HashMap<>();
    private HeldDisc heldDisc;
    private PendingInsert pendingInsert;
    private boolean cursorManaged;
    private boolean deathDeferred;
    private long renderedVersion = -1L;
    private boolean closed;

    MusicCenterMenu(UUID viewerId, UUID centerId, CenterPosition position, Location centerLocation,
                    Component title) {
        this.viewerId = Objects.requireNonNull(viewerId, "viewerId");
        this.centerId = Objects.requireNonNull(centerId, "centerId");
        this.position = Objects.requireNonNull(position, "position");
        this.centerLocation = Objects.requireNonNull(centerLocation, "centerLocation").clone();
        this.inventory = Bukkit.createInventory(this, MENU_SIZE, Objects.requireNonNull(title, "title"));
    }

    @Override
    public Inventory getInventory() {
        return inventory;
    }

    UUID viewerId() {
        return viewerId;
    }

    UUID centerId() {
        return centerId;
    }

    CenterPosition position() {
        return position;
    }

    Location centerLocation() {
        return centerLocation.clone();
    }

    long renderedVersion() {
        return renderedVersion;
    }

    Map<Integer, UUID> renderedDiscIds() {
        return renderedDiscIds;
    }

    void updateRenderedSnapshot(long version, Map<Integer, UUID> discIds) {
        this.renderedVersion = version;
        this.renderedDiscIds.clear();
        this.renderedDiscIds.putAll(discIds);
    }

    HeldDisc heldDisc() {
        return heldDisc;
    }

    void setHeldDisc(HeldDisc heldDisc) {
        this.heldDisc = heldDisc;
    }

    void clearHeldDisc() {
        this.heldDisc = null;
    }

    PendingInsert pendingInsert() {
        return pendingInsert;
    }

    void setPendingInsert(PendingInsert pendingInsert) {
        this.pendingInsert = pendingInsert;
    }

    void clearPendingInsert() {
        this.pendingInsert = null;
    }

    boolean isCursorManaged() {
        return cursorManaged;
    }

    void setCursorManaged(boolean cursorManaged) {
        this.cursorManaged = cursorManaged;
    }

    boolean isDeathDeferred() {
        return deathDeferred;
    }

    void setDeathDeferred(boolean deathDeferred) {
        this.deathDeferred = deathDeferred;
    }

    boolean isClosed() {
        return closed;
    }

    void markClosed() {
        this.closed = true;
    }

    boolean tryStartBusy() {
        return busy.compareAndSet(false, true);
    }

    void finishBusy() {
        busy.set(false);
    }

    boolean isBusy() {
        return busy.get();
    }

    static boolean isControlSlot(int slot) {
        return slot == CONTROL_SHUFFLE || slot == CONTROL_PREVIOUS || slot == CONTROL_PLAY
                || slot == CONTROL_NEXT || slot == CONTROL_REPEAT;
    }

    static boolean isLibrarySlot(int slot) {
        return slot >= LIBRARY_START && slot < LIBRARY_END;
    }
}
