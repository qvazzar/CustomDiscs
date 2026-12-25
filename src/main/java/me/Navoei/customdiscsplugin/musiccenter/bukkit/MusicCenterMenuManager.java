package me.Navoei.customdiscsplugin.musiccenter.bukkit;

import me.Navoei.customdiscsplugin.CustomDiscs;
import me.Navoei.customdiscsplugin.integration.MusicCenterAccessService;
import me.Navoei.customdiscsplugin.language.Lang;
import me.Navoei.customdiscsplugin.musiccenter.CenterPlaybackStatus;
import me.Navoei.customdiscsplugin.musiccenter.CenterPosition;
import me.Navoei.customdiscsplugin.musiccenter.CenterSession;
import me.Navoei.customdiscsplugin.musiccenter.CenterStatus;
import me.Navoei.customdiscsplugin.musiccenter.DiscRecord;
import me.Navoei.customdiscsplugin.musiccenter.ExchangeResult;
import me.Navoei.customdiscsplugin.musiccenter.ExchangeStatus;
import me.Navoei.customdiscsplugin.musiccenter.MusicCenterLibrary;
import me.Navoei.customdiscsplugin.musiccenter.MusicCenterRepository;
import me.Navoei.customdiscsplugin.musiccenter.RepeatMode;

import net.kyori.adventure.text.Component;
import net.kyori.adventure.text.format.TextDecoration;
import net.kyori.adventure.text.serializer.legacy.LegacyComponentSerializer;
import net.kyori.adventure.text.serializer.plain.PlainTextComponentSerializer;

import org.bukkit.Location;
import org.bukkit.Material;
import org.bukkit.World;
import org.bukkit.entity.Player;
import org.bukkit.event.inventory.ClickType;
import org.bukkit.event.inventory.InventoryClickEvent;
import org.bukkit.event.inventory.InventoryCloseEvent;
import org.bukkit.inventory.Inventory;
import org.bukkit.inventory.InventoryView;
import org.bukkit.inventory.ItemStack;
import org.bukkit.inventory.meta.ItemMeta;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.logging.Level;
import java.util.logging.Logger;

/**
 * Owns virtual music center menus: rendering, access checks, stale-state rejection and item movement through the
 * confirmed exchange service. All inventory and player mutations happen on the game thread.
 */
public final class MusicCenterMenuManager {

    private static final int PLAYER_STORAGE_SLOTS = 36;

    private final CustomDiscs plugin;
    private final MusicCenterManager manager;
    private final MusicCenterLibrary library;
    private final MusicCenterPlaybackManager playback;
    private final Logger logger;
    private final Map<UUID, MusicCenterMenu> menusByPlayer = new ConcurrentHashMap<>();

    public MusicCenterMenuManager(CustomDiscs plugin, MusicCenterManager manager, Logger logger) {
        this.plugin = Objects.requireNonNull(plugin, "plugin");
        this.manager = Objects.requireNonNull(manager, "manager");
        this.library = manager.library();
        this.playback = manager.playbackManager();
        this.logger = Objects.requireNonNull(logger, "logger");
    }

    public void open(Player player, UUID centerId) {
        Objects.requireNonNull(player, "player");
        Objects.requireNonNull(centerId, "centerId");
        CenterSession session = library.findById(centerId).orElse(null);
        if (session == null || !session.isReady() || session.center() == null
                || session.center().status() != CenterStatus.ACTIVE) {
            sendMessage(player, Lang.MUSIC_CENTER_NOT_READY);
            return;
        }
        MusicCenterMenu existing = menusByPlayer.remove(player.getUniqueId());
        if (existing != null) {
            existing.markClosed();
            if (player.getOpenInventory().getTopInventory().getHolder() == existing) {
                player.closeInventory();
            }
        }
        World world = plugin.getServer().getWorld(session.position().worldId());
        if (world == null) {
            sendMessage(player, Lang.MUSIC_CENTER_NOT_READY);
            return;
        }
        Location centerLocation = new Location(world,
                session.position().x(), session.position().y(), session.position().z());
        Component title = component(apply(player, Lang.MUSIC_CENTER_TITLE));
        MusicCenterMenu menu = new MusicCenterMenu(player.getUniqueId(), centerId, session.position(),
                centerLocation, title);
        menusByPlayer.put(player.getUniqueId(), menu);
        render(menu, player, session);
        player.openInventory(menu.getInventory());
    }

    public void onCenterStateChanged(UUID centerId) {
        if (centerId == null) {
            return;
        }
        MusicCenterMenu any = firstMenuForCenter(centerId);
        if (any == null) {
            return;
        }
        Location location = any.centerLocation();
        if (!manager.scheduleOnGameThread(location, "refresh music center menus center=" + centerId,
                () -> refreshCenter(centerId))) {
            logger.fine("Failed to schedule music center menu refresh for center " + centerId);
        }
    }

    public void refreshCenter(UUID centerId) {
        if (centerId == null) {
            return;
        }
        List<MusicCenterMenu> menus = menusForCenter(centerId);
        if (menus.isEmpty()) {
            return;
        }
        if (!manager.isCenterInstanceIntact(centerId)) {
            closeMenus(menus);
            return;
        }
        CenterSession session = library.findById(centerId).orElse(null);
        if (session == null || !session.isReady() || session.center() == null
                || session.center().status() != CenterStatus.ACTIVE) {
            closeMenus(menus);
            return;
        }
        for (MusicCenterMenu menu : menus) {
            if (menu.isClosed()) {
                removeMenu(menu);
                continue;
            }
            Player player = plugin.getServer().getPlayer(menu.viewerId());
            if (player == null || !player.isOnline()
                    || player.getOpenInventory().getTopInventory().getHolder() != menu) {
                removeMenu(menu);
                menu.markClosed();
                continue;
            }
            render(menu, player, session);
        }
    }

    public void closeCenter(UUID centerId) {
        if (centerId == null) {
            return;
        }
        closeMenus(menusForCenter(centerId));
    }

    public void closeAll() {
        closeMenus(new ArrayList<>(menusByPlayer.values()));
    }

    public void handleClose(Player player, MusicCenterMenu menu) {
        if (player == null || menu == null) {
            return;
        }
        if (menusByPlayer.get(player.getUniqueId()) == menu) {
            menusByPlayer.remove(player.getUniqueId());
        }
        menu.markClosed();
        menu.clearSelection();
    }

    public void handleQuit(Player player) {
        if (player == null) {
            return;
        }
        MusicCenterMenu menu = menusByPlayer.remove(player.getUniqueId());
        if (menu != null) {
            menu.markClosed();
            menu.clearSelection();
        }
    }

    public void handleClick(InventoryClickEvent event) {
        if (event.isCancelled()) {
            return;
        }
        InventoryView view = event.getView();
        if (!(view.getTopInventory().getHolder() instanceof MusicCenterMenu menu)) {
            return;
        }
        event.setCancelled(true);
        if (!(event.getWhoClicked() instanceof Player player)) {
            return;
        }
        if (!menu.viewerId().equals(player.getUniqueId()) || menu.isClosed()) {
            return;
        }
        if (menusByPlayer.get(player.getUniqueId()) != menu) {
            return;
        }
        ItemStack cursor = event.getCursor();
        if (cursor != null && !cursor.getType().isAir()) {
            return;
        }
        Inventory clicked = event.getClickedInventory();
        if (clicked == null) {
            return;
        }
        Location centerLocation = menu.centerLocation();
        if (!ensureCenterAndAccess(player, menu, centerLocation)) {
            return;
        }
        ClickType click = event.getClick();
        if (clicked.equals(view.getTopInventory())) {
            int slot = event.getSlot();
            if (slot >= MusicCenterMenu.LIBRARY_START && slot < MusicCenterMenu.LIBRARY_END) {
                handleLibraryClick(player, menu, slot, click);
            } else if (slot >= MusicCenterMenu.CONTROL_START && slot < MusicCenterMenu.MENU_SIZE) {
                if (click == ClickType.LEFT || click == ClickType.RIGHT) {
                    handleControlClick(player, menu, slot);
                }
            }
            return;
        }
        if (clicked.equals(view.getBottomInventory())) {
            int slot = event.getSlot();
            if (slot < 0 || slot >= PLAYER_STORAGE_SLOTS) {
                return;
            }
            handlePlayerClick(player, menu, slot, click);
        }
    }

    private void handleLibraryClick(Player player, MusicCenterMenu menu, int slot, ClickType click) {
        if (click == ClickType.SHIFT_LEFT) {
            handleLibraryShiftWithdraw(player, menu, slot);
        } else if (click == ClickType.LEFT) {
            handleLibraryLeft(player, menu, slot);
        } else if (click == ClickType.RIGHT) {
            handleLibraryRight(player, menu, slot);
        }
    }

    private void handleLibraryRight(Player player, MusicCenterMenu menu, int slot) {
        CenterSession session = requireFreshSession(player, menu);
        if (session == null) {
            return;
        }
        DiscRecord disc = discAt(session, slot);
        if (disc == null) {
            return;
        }
        if (!matchesRendered(menu, slot, disc.id())) {
            render(menu, player, session);
            sendMessage(player, Lang.MUSIC_CENTER_STALE);
            return;
        }
        Optional<UUID> selected = playback.selectDisc(menu.centerId(), disc.id());
        if (selected.isEmpty()) {
            sendMessage(player, Lang.MUSIC_CENTER_DISC_NOT_FOUND);
            render(menu, player, session);
            return;
        }
        refreshCenter(menu.centerId());
    }

    private void handleLibraryShiftWithdraw(Player player, MusicCenterMenu menu, int slot) {
        CenterSession session = requireFreshSession(player, menu);
        if (session == null) {
            return;
        }
        DiscRecord disc = discAt(session, slot);
        if (disc == null) {
            return;
        }
        if (!matchesRendered(menu, slot, disc.id())) {
            render(menu, player, session);
            sendMessage(player, Lang.MUSIC_CENTER_STALE);
            return;
        }
        int freeSlot = findFreePlayerSlot(player);
        if (freeSlot < 0) {
            sendMessage(player, Lang.MUSIC_CENTER_PLAYER_INVENTORY_FULL);
            return;
        }
        if (menu.isBusy() || !menu.tryStartBusy()) {
            sendMessage(player, Lang.MUSIC_CENTER_BUSY);
            return;
        }
        CompletableFuture<ExchangeResult> future = manager.playerExchange()
                .withdrawToSlot(player, menu.centerId(), slot, freeSlot);
        completeAsync(menu, player, "withdraw", future);
    }

    private void handleLibraryLeft(Player player, MusicCenterMenu menu, int slot) {
        CenterSession session = requireFreshSession(player, menu);
        if (session == null) {
            return;
        }
        MusicCenterMenu.Selection selection = menu.selection();
        DiscRecord targetDisc = discAt(session, slot);
        if (selection == null) {
            if (targetDisc == null) {
                return;
            }
            if (!matchesRendered(menu, slot, targetDisc.id())) {
                render(menu, player, session);
                sendMessage(player, Lang.MUSIC_CENTER_STALE);
                return;
            }
            menu.setSelection(new MusicCenterMenu.LibrarySelection(slot, targetDisc.id()));
            render(menu, player, session);
            return;
        }
        if (selection instanceof MusicCenterMenu.LibrarySelection librarySelection) {
            if (librarySelection.slot() == slot) {
                menu.clearSelection();
                render(menu, player, session);
                return;
            }
            DiscRecord sourceDisc = discAt(session, librarySelection.slot());
            if (sourceDisc == null || !sourceDisc.id().equals(librarySelection.discId())) {
                menu.clearSelection();
                render(menu, player, session);
                sendMessage(player, Lang.MUSIC_CENTER_DISC_NOT_FOUND);
                return;
            }
            if (!matchesRendered(menu, librarySelection.slot(), sourceDisc.id())
                    || !matchesRendered(menu, slot, targetDisc == null ? null : targetDisc.id())) {
                menu.clearSelection();
                render(menu, player, session);
                sendMessage(player, Lang.MUSIC_CENTER_STALE);
                return;
            }
            if (menu.isBusy() || !menu.tryStartBusy()) {
                sendMessage(player, Lang.MUSIC_CENTER_BUSY);
                return;
            }
            long expectedVersion = menu.renderedVersion();
            menu.clearSelection();
            CompletableFuture<ExchangeResult> future = manager.submitDatabaseTask(
                    "move music center disc center=" + menu.centerId(),
                    () -> manager.exchangeService().moveDisc(menu.centerId(), expectedVersion,
                            librarySelection.slot(), slot));
            completeAsync(menu, player, "move", future);
            return;
        }
        if (selection instanceof MusicCenterMenu.PlayerSelection playerSelection) {
            if (targetDisc != null) {
                sendMessage(player, Lang.MUSIC_CENTER_TARGET_OCCUPIED);
                return;
            }
            if (!matchesPlayerSelection(player, playerSelection)) {
                menu.clearSelection();
                render(menu, player, session);
                sendMessage(player, Lang.MUSIC_CENTER_DISC_NOT_FOUND);
                return;
            }
            if (!matchesRendered(menu, slot, null)) {
                menu.clearSelection();
                render(menu, player, session);
                sendMessage(player, Lang.MUSIC_CENTER_STALE);
                return;
            }
            ItemStack sourceStack = player.getInventory().getItem(playerSelection.slot());
            if (!MusicCenterDiscEligibility.isSupportedDisc(sourceStack) || sourceStack.getAmount() != 1) {
                menu.clearSelection();
                render(menu, player, session);
                sendMessage(player, Lang.MUSIC_CENTER_NOT_A_DISC);
                return;
            }
            if (menu.isBusy() || !menu.tryStartBusy()) {
                sendMessage(player, Lang.MUSIC_CENTER_BUSY);
                return;
            }
            menu.clearSelection();
            CompletableFuture<ExchangeResult> future = manager.playerExchange()
                    .deposit(player, menu.centerId(), playerSelection.slot(), slot);
            completeAsync(menu, player, "deposit", future);
        }
    }

    private void handlePlayerClick(Player player, MusicCenterMenu menu, int slot, ClickType click) {
        if (click == ClickType.SHIFT_LEFT) {
            handlePlayerShiftDeposit(player, menu, slot);
        } else if (click == ClickType.LEFT) {
            handlePlayerLeft(player, menu, slot);
        }
    }

    private void handlePlayerShiftDeposit(Player player, MusicCenterMenu menu, int slot) {
        CenterSession session = requireFreshSession(player, menu);
        if (session == null) {
            return;
        }
        ItemStack stack = player.getInventory().getItem(slot);
        if (!MusicCenterDiscEligibility.isSupportedDisc(stack)) {
            return;
        }
        if (stack.getAmount() != 1) {
            sendMessage(player, Lang.MUSIC_CENTER_NOT_A_DISC);
            return;
        }
        int freeCenterSlot = findFreeLibrarySlot(session);
        if (freeCenterSlot < 0) {
            sendMessage(player, Lang.MUSIC_CENTER_LIBRARY_FULL);
            return;
        }
        if (menu.isBusy() || !menu.tryStartBusy()) {
            sendMessage(player, Lang.MUSIC_CENTER_BUSY);
            return;
        }
        CompletableFuture<ExchangeResult> future = manager.playerExchange()
                .deposit(player, menu.centerId(), slot, freeCenterSlot);
        completeAsync(menu, player, "deposit", future);
    }

    private void handlePlayerLeft(Player player, MusicCenterMenu menu, int slot) {
        CenterSession session = requireFreshSession(player, menu);
        if (session == null) {
            return;
        }
        ItemStack clickedItem = player.getInventory().getItem(slot);
        MusicCenterMenu.Selection selection = menu.selection();
        if (selection == null) {
            if (!MusicCenterDiscEligibility.isSupportedDisc(clickedItem)) {
                return;
            }
            if (clickedItem.getAmount() != 1) {
                sendMessage(player, Lang.MUSIC_CENTER_NOT_A_DISC);
                return;
            }
            byte[] data = snapshotItem(clickedItem);
            if (data == null) {
                sendMessage(player, Lang.MUSIC_CENTER_ACTION_FAILED);
                return;
            }
            menu.setSelection(new MusicCenterMenu.PlayerSelection(slot, data));
            render(menu, player, session);
            return;
        }
        if (selection instanceof MusicCenterMenu.PlayerSelection playerSelection) {
            if (playerSelection.slot() == slot) {
                menu.clearSelection();
                render(menu, player, session);
                return;
            }
            if (!MusicCenterDiscEligibility.isSupportedDisc(clickedItem)) {
                return;
            }
            if (clickedItem.getAmount() != 1) {
                sendMessage(player, Lang.MUSIC_CENTER_NOT_A_DISC);
                return;
            }
            byte[] data = snapshotItem(clickedItem);
            if (data == null) {
                sendMessage(player, Lang.MUSIC_CENTER_ACTION_FAILED);
                return;
            }
            menu.setSelection(new MusicCenterMenu.PlayerSelection(slot, data));
            render(menu, player, session);
            return;
        }
        if (selection instanceof MusicCenterMenu.LibrarySelection librarySelection) {
            if (clickedItem != null && !clickedItem.getType().isAir()) {
                sendMessage(player, Lang.MUSIC_CENTER_TARGET_OCCUPIED);
                return;
            }
            DiscRecord source = discAt(session, librarySelection.slot());
            if (source == null || !source.id().equals(librarySelection.discId())) {
                menu.clearSelection();
                render(menu, player, session);
                sendMessage(player, Lang.MUSIC_CENTER_DISC_NOT_FOUND);
                return;
            }
            if (!matchesRendered(menu, librarySelection.slot(), source.id())) {
                menu.clearSelection();
                render(menu, player, session);
                sendMessage(player, Lang.MUSIC_CENTER_STALE);
                return;
            }
            if (menu.isBusy() || !menu.tryStartBusy()) {
                sendMessage(player, Lang.MUSIC_CENTER_BUSY);
                return;
            }
            menu.clearSelection();
            CompletableFuture<ExchangeResult> future = manager.playerExchange()
                    .withdrawToSlot(player, menu.centerId(), librarySelection.slot(), slot);
            completeAsync(menu, player, "withdraw", future);
        }
    }

    private void handleControlClick(Player player, MusicCenterMenu menu, int slot) {
        CenterSession session = requireFreshSession(player, menu);
        if (session == null) {
            return;
        }
        CenterPlaybackStatus status = playback.status(menu.centerId()).orElse(null);
        if (status == null) {
            sendMessage(player, Lang.MUSIC_CENTER_NOT_READY);
            return;
        }
        switch (slot) {
            case MusicCenterMenu.CONTROL_PREVIOUS -> playback.goToPrevious(menu.centerId());
            case MusicCenterMenu.CONTROL_NEXT -> playback.skipToNext(menu.centerId());
            case MusicCenterMenu.CONTROL_PLAY -> playback.startPlayback(menu.centerId());
            case MusicCenterMenu.CONTROL_STOP -> playback.stopPlayback(menu.centerId());
            case MusicCenterMenu.CONTROL_SHUFFLE -> playback.setShuffle(menu.centerId(), !status.shuffle());
            case MusicCenterMenu.CONTROL_REPEAT -> playback.setRepeatMode(menu.centerId(), nextRepeat(status.repeatMode()));
            default -> {
                return;
            }
        }
        refreshCenter(menu.centerId());
    }

    private void completeAsync(MusicCenterMenu menu, Player player, String action,
                               CompletableFuture<ExchangeResult> future) {
        if (future == null) {
            menu.finishBusy();
            sendMessage(player, Lang.MUSIC_CENTER_ACTION_FAILED);
            return;
        }
        future.whenComplete((result, error) -> {
            Runnable task = () -> {
                menu.finishBusy();
                if (!player.isOnline() || menu.isClosed()) {
                    return;
                }
                if (error != null || result == null) {
                    logger.log(Level.WARNING, "Music center menu " + action + " failed center="
                            + menu.centerId() + " player=" + player.getUniqueId(), error);
                    sendMessage(player, Lang.MUSIC_CENTER_ACTION_FAILED);
                } else if (!result.isSuccess()) {
                    if (CustomDiscs.isDebugMode()) {
                        logger.info("Music center menu " + action + " rejected center=" + menu.centerId()
                                + " player=" + player.getUniqueId() + " status=" + result.status()
                                + " message=" + result.message());
                    }
                    sendExchangeError(player, result.status());
                }
                refreshCenter(menu.centerId());
            };
            Location location = menu.centerLocation();
            boolean scheduled = location != null && manager.scheduleOnGameThread(location,
                    "finish music center menu " + action, task);
            if (!scheduled) {
                menu.finishBusy();
            }
        });
    }

    private void sendExchangeError(Player player, ExchangeStatus status) {
        Lang message = switch (status) {
            case REJECTED_STALE -> Lang.MUSIC_CENTER_STALE;
            case REJECTED_SLOT_OCCUPIED -> Lang.MUSIC_CENTER_SLOT_OCCUPIED;
            case REJECTED_NOT_FOUND -> Lang.MUSIC_CENTER_DISC_NOT_FOUND;
            case REJECTED_CENTER_NOT_READY -> Lang.MUSIC_CENTER_NOT_READY;
            case REJECTED_BLOCKED, REJECTED_RETIRED -> Lang.MUSIC_CENTER_ITEM_BLOCKED;
            case REJECTED_INVALID -> Lang.MUSIC_CENTER_INVALID_ACTION;
            case OK, FAILED, DISPUTED -> Lang.MUSIC_CENTER_ACTION_FAILED;
        };
        sendMessage(player, message);
    }

    private CenterSession requireFreshSession(Player player, MusicCenterMenu menu) {
        CenterSession session = library.findById(menu.centerId()).orElse(null);
        if (session == null || !session.isReady() || session.center() == null
                || session.center().status() != CenterStatus.ACTIVE) {
            sendMessage(player, Lang.MUSIC_CENTER_NOT_READY);
            closeMenu(menu);
            return null;
        }
        if (menu.renderedVersion() != session.center().stateVersion()) {
            render(menu, player, session);
            sendMessage(player, Lang.MUSIC_CENTER_STALE);
            return null;
        }
        return session;
    }

    private boolean ensureCenterAndAccess(Player player, MusicCenterMenu menu, Location centerLocation) {
        if (!manager.isAvailable() || !manager.isCenterInstanceIntact(menu.centerId())) {
            sendMessage(player, Lang.MUSIC_CENTER_NOT_READY);
            closeMenu(menu);
            return false;
        }
        MusicCenterAccessService accessService = manager.accessService();
        if (accessService == null) {
            sendMessage(player, Lang.MUSIC_CENTER_ACCESS_DENIED);
            return false;
        }
        MusicCenterAccessService.Decision decision = accessService.check(player, centerLocation);
        if (!decision.allowed()) {
            if (CustomDiscs.isDebugMode()) {
                logger.info("Music center access denied player=" + player.getUniqueId()
                        + " center=" + menu.centerId()
                        + " denied=" + String.join(",", decision.deniedProviders())
                        + " failed=" + String.join(",", decision.failedProviders()));
            }
            sendMessage(player, Lang.MUSIC_CENTER_ACCESS_DENIED);
            return false;
        }
        return true;
    }

    private void render(MusicCenterMenu menu, Player player, CenterSession session) {
        if (menu.isClosed()) {
            return;
        }
        CenterPlaybackStatus status = playback.status(menu.centerId()).orElse(null);
        if (status == null) {
            return;
        }
        Inventory inventory = menu.getInventory();
        inventory.clear();
        List<DiscRecord> discs = new ArrayList<>(session.discs());
        discs.sort(Comparator.comparingInt(DiscRecord::slot));
        Map<Integer, UUID> discIds = new HashMap<>();
        Map<UUID, DiscRecord> discsById = new HashMap<>();
        for (DiscRecord disc : discs) {
            discIds.put(disc.slot(), disc.id());
            discsById.put(disc.id(), disc);
        }
        long version = session.center() == null ? -1L : session.center().stateVersion();
        menu.updateRenderedSnapshot(version, discIds);
        validateSelection(menu, player, discsById);

        UUID currentId = status.currentDiscId();
        int currentIndex = currentId == null ? -1 : status.order().indexOf(currentId);
        int position = currentIndex < 0 ? 0 : currentIndex + 1;
        int total = status.order().size();
        for (DiscRecord disc : discs) {
            ItemStack display = renderDisc(player, disc, currentId, menu.selection());
            if (disc.slot() >= MusicCenterMenu.LIBRARY_START && disc.slot() < MusicCenterMenu.LIBRARY_END) {
                inventory.setItem(disc.slot(), display);
            }
        }
        inventory.setItem(MusicCenterMenu.INFO_TRACK,
                infoTrackItem(player, status, currentId, discsById, position, total));
        inventory.setItem(MusicCenterMenu.INFO_STATE, infoStateItem(player, status));
        inventory.setItem(MusicCenterMenu.INFO_QUEUE, infoQueueItem(player, position, total));
        inventory.setItem(MusicCenterMenu.INFO_SHUFFLE, infoShuffleItem(player, status));
        inventory.setItem(MusicCenterMenu.INFO_REPEAT, infoRepeatItem(player, status));
        inventory.setItem(MusicCenterMenu.HINT_MOVE, hintMoveItem(player, menu.selection(), discsById));
        inventory.setItem(MusicCenterMenu.HINT_SHIFT,
                serviceItem(Material.OAK_SIGN, apply(player, Lang.MUSIC_CENTER_HINT_SHIFT_NAME),
                        List.of(text(player, Lang.MUSIC_CENTER_HINT_SHIFT_LORE))));
        inventory.setItem(MusicCenterMenu.HINT_PLAY,
                serviceItem(Material.JUKEBOX, apply(player, Lang.MUSIC_CENTER_HINT_PLAY_NAME),
                        List.of(text(player, Lang.MUSIC_CENTER_HINT_PLAY_LORE))));
        inventory.setItem(MusicCenterMenu.INFO_CENTER, infoCenterItem(player, menu.position()));
        inventory.setItem(MusicCenterMenu.CONTROL_PREVIOUS,
                serviceItem(Material.SPECTRAL_ARROW, apply(player, Lang.MUSIC_CENTER_CONTROL_PREVIOUS_NAME),
                        List.of(text(player, Lang.MUSIC_CENTER_CONTROL_PREVIOUS_LORE))));
        inventory.setItem(MusicCenterMenu.CONTROL_NEXT,
                serviceItem(Material.ARROW, apply(player, Lang.MUSIC_CENTER_CONTROL_NEXT_NAME),
                        List.of(text(player, Lang.MUSIC_CENTER_CONTROL_NEXT_LORE))));
        inventory.setItem(MusicCenterMenu.CONTROL_PLAY,
                serviceItem(Material.LIME_DYE, apply(player, Lang.MUSIC_CENTER_CONTROL_START_NAME),
                        List.of(text(player, Lang.MUSIC_CENTER_CONTROL_START_LORE))));
        inventory.setItem(MusicCenterMenu.CONTROL_STOP,
                serviceItem(Material.RED_DYE, apply(player, Lang.MUSIC_CENTER_CONTROL_STOP_NAME),
                        List.of(text(player, Lang.MUSIC_CENTER_CONTROL_STOP_LORE))));
        inventory.setItem(MusicCenterMenu.CONTROL_SHUFFLE,
                serviceItem(Material.FIREWORK_STAR,
                        apply(player, Lang.MUSIC_CENTER_CONTROL_SHUFFLE_NAME, "%state%",
                                apply(player, status.shuffle()
                                        ? Lang.MUSIC_CENTER_MODE_ENABLED : Lang.MUSIC_CENTER_MODE_DISABLED)),
                        List.of(text(player, Lang.MUSIC_CENTER_CONTROL_SHUFFLE_LORE))));
        inventory.setItem(MusicCenterMenu.CONTROL_REPEAT,
                serviceItem(Material.REPEATER,
                        apply(player, Lang.MUSIC_CENTER_CONTROL_REPEAT_NAME, "%state%",
                                repeatText(player, status.repeatMode())),
                        List.of(text(player, Lang.MUSIC_CENTER_CONTROL_REPEAT_LORE))));
        for (int fillerSlot = MusicCenterMenu.CONTROL_FILLER_START;
             fillerSlot < MusicCenterMenu.CONTROL_FILLER_END; fillerSlot++) {
            inventory.setItem(fillerSlot,
                    serviceItem(Material.GRAY_STAINED_GLASS_PANE, apply(player, Lang.MUSIC_CENTER_FILLER_NAME),
                            List.of()));
        }
    }

    private void validateSelection(MusicCenterMenu menu, Player player, Map<UUID, DiscRecord> discsById) {
        MusicCenterMenu.Selection selection = menu.selection();
        if (selection == null) {
            return;
        }
        if (selection instanceof MusicCenterMenu.LibrarySelection librarySelection) {
            DiscRecord disc = discsById.get(librarySelection.discId());
            if (disc == null || disc.slot() != librarySelection.slot()) {
                menu.clearSelection();
            }
            return;
        }
        if (selection instanceof MusicCenterMenu.PlayerSelection playerSelection) {
            if (!matchesPlayerSelection(player, playerSelection)) {
                menu.clearSelection();
            }
        }
    }

    private boolean matchesPlayerSelection(Player player, MusicCenterMenu.PlayerSelection selection) {
        if (selection.slot() < 0 || selection.slot() >= PLAYER_STORAGE_SLOTS) {
            return false;
        }
        ItemStack stack = player.getInventory().getItem(selection.slot());
        if (stack == null || stack.getType().isAir()) {
            return false;
        }
        try {
            return Arrays.equals(selection.itemData(), MusicCenterItemCodec.serialize(stack));
        } catch (RuntimeException e) {
            return false;
        }
    }

    private boolean matchesRendered(MusicCenterMenu menu, int slot, UUID expectedDiscId) {
        UUID rendered = menu.renderedDiscIds().get(slot);
        return Objects.equals(rendered, expectedDiscId);
    }

    private ItemStack renderDisc(Player player, DiscRecord disc, UUID currentDiscId,
                                 MusicCenterMenu.Selection selection) {
        ItemStack copy;
        try {
            ItemStack stored = MusicCenterItemCodec.deserialize(disc.itemData());
            if (stored == null || stored.getType().isAir()) {
                throw new IllegalArgumentException("Empty stored disc");
            }
            copy = stored.clone();
        } catch (RuntimeException e) {
            copy = new ItemStack(Material.BARRIER);
            ItemMeta fallbackMeta = copy.getItemMeta();
            if (fallbackMeta != null) {
                fallbackMeta.displayName(text(player, Lang.MUSIC_CENTER_UNKNOWN_TRACK));
                copy.setItemMeta(fallbackMeta);
            }
            return copy;
        }
        ItemMeta meta = copy.getItemMeta();
        if (meta == null) {
            return copy;
        }
        List<Component> lore = new ArrayList<>();
        if (meta.lore() != null) {
            lore.addAll(meta.lore());
        }
        if (disc.id().equals(currentDiscId)) {
            lore.add(text(player, Lang.MUSIC_CENTER_ITEM_CURRENT_MARK));
        }
        if (selection instanceof MusicCenterMenu.LibrarySelection librarySelection
                && librarySelection.slot() == disc.slot()
                && librarySelection.discId().equals(disc.id())) {
            lore.add(text(player, Lang.MUSIC_CENTER_ITEM_SOURCE_MARK));
        }
        meta.lore(lore);
        copy.setItemMeta(meta);
        return copy;
    }

    private ItemStack infoTrackItem(Player player, CenterPlaybackStatus status, UUID currentId,
                                    Map<UUID, DiscRecord> discsById, int position, int total) {
        List<Component> lore = new ArrayList<>();
        DiscRecord disc = currentId == null ? null : discsById.get(currentId);
        if (disc != null) {
            String title = status.currentTitle();
            if (title == null || title.isBlank()) {
                title = discTitle(player, disc);
            }
            lore.add(text(player, Lang.MUSIC_CENTER_INFO_TRACK_TITLE, "%title%", title));
            lore.add(text(player, Lang.MUSIC_CENTER_INFO_TRACK_META,
                    "%slot%", Integer.toString(disc.slot()),
                    "%position%", Integer.toString(position),
                    "%total%", Integer.toString(total)));
        } else {
            lore.add(text(player, Lang.MUSIC_CENTER_TRACK_NONE));
        }
        return serviceItem(Material.PAPER, apply(player, Lang.MUSIC_CENTER_INFO_TRACK_NAME), lore);
    }

    private ItemStack infoStateItem(Player player, CenterPlaybackStatus status) {
        String state = apply(player, status.playing()
                ? Lang.MUSIC_CENTER_STATE_PLAYING : Lang.MUSIC_CENTER_STATE_STOPPED);
        return serviceItem(Material.BELL, apply(player, Lang.MUSIC_CENTER_INFO_STATE_NAME),
                List.of(component(state)));
    }

    private ItemStack infoQueueItem(Player player, int position, int total) {
        Component lore = text(player, Lang.MUSIC_CENTER_INFO_QUEUE_LORE,
                "%position%", Integer.toString(position), "%total%", Integer.toString(total));
        return serviceItem(Material.BOOK, apply(player, Lang.MUSIC_CENTER_INFO_QUEUE_NAME),
                List.of(lore));
    }

    private ItemStack infoShuffleItem(Player player, CenterPlaybackStatus status) {
        String state = apply(player, status.shuffle()
                ? Lang.MUSIC_CENTER_MODE_ENABLED : Lang.MUSIC_CENTER_MODE_DISABLED);
        return serviceItem(Material.AMETHYST_SHARD, apply(player, Lang.MUSIC_CENTER_INFO_SHUFFLE_NAME),
                List.of(component(state)));
    }

    private ItemStack infoRepeatItem(Player player, CenterPlaybackStatus status) {
        return serviceItem(Material.CLOCK, apply(player, Lang.MUSIC_CENTER_INFO_REPEAT_NAME),
                List.of(component(repeatText(player, status.repeatMode()))));
    }

    private ItemStack infoCenterItem(Player player, CenterPosition position) {
        World world = plugin.getServer().getWorld(position.worldId());
        String worldName = world == null ? "?" : world.getName();
        Component lore = text(player, Lang.MUSIC_CENTER_INFO_CENTER_LORE,
                "%world%", worldName,
                "%x%", Integer.toString(position.x()),
                "%y%", Integer.toString(position.y()),
                "%z%", Integer.toString(position.z()));
        return serviceItem(Material.COMPASS, apply(player, Lang.MUSIC_CENTER_INFO_CENTER_NAME),
                List.of(lore));
    }

    private ItemStack hintMoveItem(Player player, MusicCenterMenu.Selection selection,
                                   Map<UUID, DiscRecord> discsById) {
        List<Component> lore = new ArrayList<>();
        lore.add(text(player, Lang.MUSIC_CENTER_HINT_MOVE_LORE));
        if (selection instanceof MusicCenterMenu.LibrarySelection librarySelection) {
            DiscRecord disc = discsById.get(librarySelection.discId());
            String title = disc == null ? apply(player, Lang.MUSIC_CENTER_UNKNOWN_TRACK)
                    : discTitle(player, disc);
            lore.add(text(player, Lang.MUSIC_CENTER_HINT_MOVE_SELECTED_LIBRARY,
                    "%slot%", Integer.toString(librarySelection.slot()), "%title%", title));
        } else if (selection instanceof MusicCenterMenu.PlayerSelection playerSelection) {
            lore.add(text(player, Lang.MUSIC_CENTER_HINT_MOVE_SELECTED_PLAYER,
                    "%slot%", Integer.toString(playerSelection.slot())));
        } else {
            lore.add(text(player, Lang.MUSIC_CENTER_HINT_MOVE_NONE));
        }
        return serviceItem(Material.PAPER, apply(player, Lang.MUSIC_CENTER_HINT_MOVE_NAME), lore);
    }

    private String discTitle(Player player, DiscRecord disc) {
        try {
            ItemStack stack = MusicCenterItemCodec.deserialize(disc.itemData());
            if (stack == null || stack.getType().isAir()) {
                return apply(player, Lang.MUSIC_CENTER_UNKNOWN_TRACK);
            }
            ItemMeta meta = stack.getItemMeta();
            if (meta != null) {
                if (meta.lore() != null && !meta.lore().isEmpty()) {
                    String fromLore = PlainTextComponentSerializer.plainText()
                            .serialize(meta.lore().getFirst()).trim();
                    if (!fromLore.isEmpty()) {
                        return fromLore;
                    }
                }
                if (meta.displayName() != null) {
                    String fromName = PlainTextComponentSerializer.plainText()
                            .serialize(meta.displayName()).trim();
                    if (!fromName.isEmpty()) {
                        return fromName;
                    }
                }
            }
        } catch (RuntimeException e) {
            logger.fine("Failed to read title for music center disc " + disc.id() + ": " + e.getMessage());
        }
        return apply(player, Lang.MUSIC_CENTER_UNKNOWN_TRACK);
    }

    private String repeatText(Player player, RepeatMode mode) {
        return apply(player, switch (mode) {
            case OFF -> Lang.MUSIC_CENTER_REPEAT_OFF;
            case QUEUE -> Lang.MUSIC_CENTER_REPEAT_QUEUE;
            case ONE -> Lang.MUSIC_CENTER_REPEAT_ONE;
        });
    }

    private ItemStack serviceItem(Material material, String name, List<Component> lore) {
        ItemStack item = new ItemStack(material);
        ItemMeta meta = item.getItemMeta();
        if (meta != null) {
            meta.displayName(component(name));
            meta.lore(lore);
            item.setItemMeta(meta);
        }
        return item;
    }

    private int findFreePlayerSlot(Player player) {
        for (int slot = 0; slot < PLAYER_STORAGE_SLOTS; slot++) {
            ItemStack item = player.getInventory().getItem(slot);
            if (item == null || item.getType().isAir()) {
                return slot;
            }
        }
        return -1;
    }

    private int findFreeLibrarySlot(CenterSession session) {
        boolean[] occupied = new boolean[MusicCenterRepository.SLOT_COUNT];
        for (DiscRecord disc : session.discs()) {
            if (disc.slot() >= 0 && disc.slot() < occupied.length) {
                occupied[disc.slot()] = true;
            }
        }
        for (int slot = 0; slot < occupied.length; slot++) {
            if (!occupied[slot]) {
                return slot;
            }
        }
        return -1;
    }

    private byte[] snapshotItem(ItemStack item) {
        try {
            return MusicCenterItemCodec.serialize(item);
        } catch (RuntimeException e) {
            logger.log(Level.WARNING, "Failed to snapshot music center menu item", e);
            return null;
        }
    }

    private DiscRecord discAt(CenterSession session, int slot) {
        for (DiscRecord disc : session.discs()) {
            if (disc.slot() == slot) {
                return disc;
            }
        }
        return null;
    }

    private RepeatMode nextRepeat(RepeatMode mode) {
        return switch (mode) {
            case OFF -> RepeatMode.QUEUE;
            case QUEUE -> RepeatMode.ONE;
            case ONE -> RepeatMode.OFF;
        };
    }

    private List<MusicCenterMenu> menusForCenter(UUID centerId) {
        List<MusicCenterMenu> result = new ArrayList<>();
        for (MusicCenterMenu menu : menusByPlayer.values()) {
            if (menu.centerId().equals(centerId)) {
                result.add(menu);
            }
        }
        return result;
    }

    private MusicCenterMenu firstMenuForCenter(UUID centerId) {
        for (MusicCenterMenu menu : menusByPlayer.values()) {
            if (menu.centerId().equals(centerId)) {
                return menu;
            }
        }
        return null;
    }

    private void closeMenus(List<MusicCenterMenu> menus) {
        for (MusicCenterMenu menu : menus) {
            closeMenu(menu);
        }
    }

    private void closeMenu(MusicCenterMenu menu) {
        if (menu == null) {
            return;
        }
        removeMenu(menu);
        menu.markClosed();
        Player player = plugin.getServer().getPlayer(menu.viewerId());
        if (player != null && player.isOnline()
                && player.getOpenInventory().getTopInventory().getHolder() == menu) {
            player.closeInventory();
        }
    }

    private void removeMenu(MusicCenterMenu menu) {
        menusByPlayer.remove(menu.viewerId(), menu);
    }

    private void sendMessage(Player player, Lang lang, String... replacements) {
        player.sendMessage(component(Lang.PREFIX.forPlayer(player) + apply(player, lang, replacements)));
    }

    private static Component text(Player player, Lang lang, String... replacements) {
        return component(apply(player, lang, replacements));
    }

    private static String apply(Player player, Lang lang, String... replacements) {
        String value = lang.forPlayer(player);
        for (int i = 0; i + 1 < replacements.length; i += 2) {
            value = value.replace(replacements[i], replacements[i + 1]);
        }
        return value;
    }

    private static Component component(String legacyText) {
        return LegacyComponentSerializer.legacyAmpersand().deserialize(legacyText)
                .decorationIfAbsent(TextDecoration.ITALIC, TextDecoration.State.FALSE);
    }
}
