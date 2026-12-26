package me.Navoei.customdiscsplugin.musiccenter.bukkit;

import me.Navoei.customdiscsplugin.musiccenter.CenterPosition;

import net.kyori.adventure.text.Component;

import org.bukkit.Bukkit;
import org.bukkit.Location;
import org.bukkit.inventory.Inventory;
import org.bukkit.inventory.InventoryHolder;

import java.util.Arrays;
import java.util.HashMap;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * Virtual 45-slot music center menu. All clicks are handled by {@link MusicCenterMenuManager}; the item on the
 * player's real cursor stays empty and service items never leave the top inventory.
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

    sealed interface Selection permits LibrarySelection, PlayerSelection {
    }

    record LibrarySelection(int slot, UUID discId) implements Selection {
        LibrarySelection {
            Objects.requireNonNull(discId, "discId");
        }
    }

    record PlayerSelection(int slot, byte[] itemData) implements Selection {
        PlayerSelection {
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
    private Selection selection;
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

    Selection selection() {
        return selection;
    }

    void setSelection(Selection selection) {
        this.selection = selection;
    }

    void clearSelection() {
        this.selection = null;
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

    static boolean samePlayerSelection(PlayerSelection selection, byte[] itemData) {
        return selection != null && itemData != null && Arrays.equals(selection.itemData(), itemData);
    }
}
