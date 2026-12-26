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
import me.Navoei.customdiscsplugin.musiccenter.JournalEntry;
import me.Navoei.customdiscsplugin.musiccenter.JournalState;
import me.Navoei.customdiscsplugin.musiccenter.MusicCenterLibrary;
import me.Navoei.customdiscsplugin.musiccenter.MusicCenterRepository;
import me.Navoei.customdiscsplugin.musiccenter.RepeatMode;

import net.kyori.adventure.text.Component;
import net.kyori.adventure.text.format.TextDecoration;
import net.kyori.adventure.text.serializer.legacy.LegacyComponentSerializer;
import net.kyori.adventure.text.serializer.plain.PlainTextComponentSerializer;

import org.bukkit.Location;
import org.bukkit.NamespacedKey;
import org.bukkit.Server;
import org.bukkit.Material;
import org.bukkit.World;
import org.bukkit.entity.Item;
import org.bukkit.entity.Player;
import org.bukkit.event.inventory.ClickType;
import org.bukkit.event.inventory.InventoryClickEvent;
import org.bukkit.event.inventory.InventoryCloseEvent;
import org.bukkit.event.inventory.InventoryDragEvent;
import org.bukkit.event.player.PlayerDropItemEvent;
import org.bukkit.inventory.Inventory;
import org.bukkit.inventory.InventoryView;
import org.bukkit.inventory.ItemStack;
import org.bukkit.inventory.meta.ItemMeta;
import org.bukkit.inventory.meta.components.CustomModelDataComponent;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.Consumer;
import java.util.function.Function;
import java.util.logging.Level;
import java.util.logging.Logger;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Owns virtual music center menus: rendering, access checks, stale-state rejection and real cursor item movement
 * through the confirmed exchange service. All inventory, cursor and player mutations happen on the game thread;
 * SQLite work runs on the manager's serialized database thread.
 */
public final class MusicCenterMenuManager {

    private static final int PLAYER_STORAGE_SLOTS = 36;
    private static final int HOTBAR_SLOTS = 9;
    private static final Pattern PLACEHOLDER_PATTERN = Pattern.compile("%[a-zA-Z0-9_]+%");

    private final CustomDiscs plugin;
    private final MusicCenterManager manager;
    private final MusicCenterLibrary library;
    private final MusicCenterPlaybackManager playback;
    private final Logger logger;
    private final Function<UUID, Player> playerLookup;
    private final Map<UUID, MusicCenterMenu> menusByPlayer = new ConcurrentHashMap<>();
    private final Map<UUID, Map<Integer, HeldSlot>> reservations = new HashMap<>();
    private final Map<UUID, Map<Integer, OperationClaim>> operations = new HashMap<>();
    private final Map<UUID, DeferredPendingReturn> deferredDeathReturns = new HashMap<>();
    private volatile MusicCenterGuiConfig guiConfig = MusicCenterGuiConfig.defaults();

    public MusicCenterMenuManager(CustomDiscs plugin, MusicCenterManager manager, Logger logger) {
        this(Objects.requireNonNull(plugin, "plugin"), manager, logger, uuid -> {
            Server server = plugin.getServer();
            return server == null ? null : server.getPlayer(uuid);
        });
    }

    MusicCenterMenuManager(CustomDiscs plugin, MusicCenterManager manager, Logger logger,
                           Function<UUID, Player> playerLookup) {
        this.plugin = plugin;
        this.manager = Objects.requireNonNull(manager, "manager");
        this.library = manager.library();
        this.playback = manager.playbackManager();
        this.logger = Objects.requireNonNull(logger, "logger");
        this.playerLookup = Objects.requireNonNull(playerLookup, "playerLookup");
    }

    MusicCenterMenuManager(MusicCenterManager manager, Logger logger, Function<UUID, Player> playerLookup) {
        this(null, manager, logger, playerLookup);
    }

    public void setGuiConfig(MusicCenterGuiConfig guiConfig) {
        this.guiConfig = Objects.requireNonNull(guiConfig, "guiConfig");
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
            detachSession(player, existing, true);
        }
        World world = plugin.getServer().getWorld(session.position().worldId());
        if (world == null) {
            sendMessage(player, Lang.MUSIC_CENTER_NOT_READY);
            return;
        }
        Location centerLocation = new Location(world,
                session.position().x(), session.position().y(), session.position().z());
        Component title = component(guiConfig.title());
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
        if (!deferredDeathReturns.isEmpty()) {
            List<Map.Entry<UUID, DeferredPendingReturn>> entries =
                    new ArrayList<>(deferredDeathReturns.entrySet());
            deferredDeathReturns.clear();
            for (Map.Entry<UUID, DeferredPendingReturn> entry : entries) {
                Player player = playerLookup.apply(entry.getKey());
                if (player != null && isCurrentPlayer(player)) {
                    resolveDeferredPendingReturn(player, entry.getValue());
                } else {
                    submitDisputePendingJournal(entry.getValue().journalId(),
                            entry.getValue().reason() + ": player unavailable during shutdown");
                }
            }
        }
    }

    public void handleClose(Player player, MusicCenterMenu menu) {
        if (player == null || menu == null) {
            return;
        }
        if (menusByPlayer.get(player.getUniqueId()) == menu) {
            menusByPlayer.remove(player.getUniqueId());
        }
        detachSession(player, menu, false);
    }

    public void handleQuit(Player player) {
        if (player == null) {
            return;
        }
        MusicCenterMenu menu = menusByPlayer.remove(player.getUniqueId());
        if (menu != null) {
            detachSession(player, menu, false);
        }
        DeferredPendingReturn deferred = deferredDeathReturns.remove(player.getUniqueId());
        if (deferred != null) {
            resolveDeferredPendingReturn(player, deferred);
        }
    }

    public void handleDeath(Player player) {
        if (player == null) {
            return;
        }
        MusicCenterMenu menu = menusByPlayer.remove(player.getUniqueId());
        if (menu == null) {
            return;
        }
        menu.markClosed();
        menu.setDeathDeferred(true);
        if (menu.isBusy() && menu.pendingInsert() != null) {
            clearManagedCursor(player, menu);
        } else {
            finishDeathDetachedSession(player, menu);
        }
        if (player.getOpenInventory().getTopInventory().getHolder() == menu) {
            player.closeInventory();
        }
    }

    public void handleDeathCancelled(Player player) {
        if (player == null) {
            return;
        }
        MusicCenterMenu menu = menusByPlayer.remove(player.getUniqueId());
        if (menu != null) {
            detachSession(player, menu, true);
        }
        DeferredPendingReturn deferred = deferredDeathReturns.remove(player.getUniqueId());
        if (deferred != null) {
            resolveDeferredPendingReturn(player, deferred);
        }
    }

    public void handleRespawn(Player player) {
        if (player == null) {
            return;
        }
        DeferredPendingReturn deferred = deferredDeathReturns.remove(player.getUniqueId());
        if (deferred != null) {
            resolveDeferredPendingReturn(player, deferred);
        }
    }

    private void finishDeathDetachedSession(Player player, MusicCenterMenu menu) {
        MusicCenterMenu.HeldDisc held = menu.heldDisc();
        MusicCenterMenu.PendingInsert pending = menu.pendingInsert();
        clearManagedCursor(player, menu);
        if (held != null) {
            removeReservation(menu.centerId(), held.slot(), menu.viewerId(), held.discId());
        }
        menu.setCursorManaged(false);
        menu.clearHeldDisc();
        menu.clearPendingInsert();
        if (pending != null) {
            deferPendingForRespawn(menu.viewerId(), pending, "Death interrupted pending swap");
        }
        refreshCenter(menu.centerId());
    }

    private void deferPendingForRespawn(UUID playerId, MusicCenterMenu.PendingInsert pending, String reason) {
        DeferredPendingReturn next = new DeferredPendingReturn(pending.journalId(), pending.itemData(), reason);
        DeferredPendingReturn previous = deferredDeathReturns.put(playerId, next);
        if (previous != null && !previous.journalId().equals(next.journalId())) {
            submitDisputePendingJournal(previous.journalId(),
                    "Replaced deferred pending return after another death");
        }
    }

    private void resolveDeferredPendingReturn(Player player, DeferredPendingReturn deferred) {
        if (!isCurrentPlayer(player)) {
            submitDisputePendingJournal(deferred.journalId(),
                    deferred.reason() + ": player identity changed before return");
            return;
        }
        boolean confirmed = deliverPendingItemConfirmed(player, deferred.itemData());
        if (confirmed) {
            submitAbortPendingJournal(deferred.journalId(), deferred.reason());
        } else {
            submitDisputePendingJournal(deferred.journalId(),
                    deferred.reason() + ": pending item return was not confirmed");
        }
    }

    public void handleManagedDrop(Player player, MusicCenterMenu menu, PlayerDropItemEvent event) {
        if (player == null || menu == null || event == null) {
            return;
        }
        MusicCenterMenu.HeldDisc held = menu.heldDisc();
        if (held == null) {
            return;
        }
        ItemStack dropped = event.getItemDrop().getItemStack();
        if (!matchesAny(dropped, held.itemData())) {
            return;
        }
        event.setCancelled(true);
        if (menu.isBusy() || menu.isClosed()) {
            return;
        }
        if (!ensureCenterAndAccess(player, menu, menu.centerLocation())) {
            return;
        }
        CenterSession session = requireFreshSession(player, menu);
        if (session == null) {
            return;
        }
        MusicCenterMenu.PendingInsert pending = menu.pendingInsert();
        if (pending != null) {
            startDropPendingSwap(player, menu, held, pending);
        } else {
            startDropReservedDisc(player, menu, held);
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
        if (!(event.getWhoClicked() instanceof Player player)) {
            event.setCancelled(true);
            return;
        }
        if (!menu.viewerId().equals(player.getUniqueId()) || menu.isClosed()
                || menusByPlayer.get(player.getUniqueId()) != menu
                || player.getOpenInventory().getTopInventory().getHolder() != menu) {
            event.setCancelled(true);
            return;
        }
        if (!ensureCenterAndAccess(player, menu, menu.centerLocation())) {
            event.setCancelled(true);
            return;
        }
        if (menu.isBusy()) {
            event.setCancelled(true);
            sendMessage(player, Lang.MUSIC_CENTER_BUSY);
            return;
        }
        CenterSession session = requireFreshSession(player, menu);
        if (session == null) {
            event.setCancelled(true);
            return;
        }
        int rawSlot = event.getRawSlot();
        if (rawSlot < 0) {
            event.setCancelled(true);
            return;
        }
        if (rawSlot < MusicCenterMenu.MENU_SIZE) {
            event.setCancelled(true);
            handleTopClick(event, player, menu, session, rawSlot);
            return;
        }
        handleBottomClick(event, player, menu, session, view);
    }

    public void handleDrag(InventoryDragEvent event) {
        InventoryView view = event.getView();
        if (!(view.getTopInventory().getHolder() instanceof MusicCenterMenu menu)) {
            return;
        }
        if (!(event.getWhoClicked() instanceof Player player)) {
            event.setCancelled(true);
            return;
        }
        if (!ensureCenterAndAccess(player, menu, menu.centerLocation())) {
            event.setCancelled(true);
            return;
        }
        if (menu.isBusy() || menu.heldDisc() != null || menu.isClosed()) {
            event.setCancelled(true);
            return;
        }
        for (int rawSlot : event.getRawSlots()) {
            if (rawSlot >= 0 && rawSlot < MusicCenterMenu.MENU_SIZE) {
                event.setCancelled(true);
                return;
            }
        }
        if (requireFreshSession(player, menu) == null) {
            event.setCancelled(true);
        }
    }

    private void handleTopClick(InventoryClickEvent event, Player player, MusicCenterMenu menu,
                                CenterSession session, int slot) {
        ClickType click = event.getClick();
        if (MusicCenterMenu.isControlSlot(slot)) {
            if (click != ClickType.LEFT && click != ClickType.RIGHT) {
                return;
            }
            ItemStack cursor = safeCursor(player);
            if (!isEmpty(cursor) || menu.heldDisc() != null || menu.pendingInsert() != null) {
                return;
            }
            handleControlClick(player, menu, session, slot);
            return;
        }
        if (!MusicCenterMenu.isLibrarySlot(slot)) {
            return;
        }
        UUID playerId = player.getUniqueId();
        if (isSlotLockedByOther(menu.centerId(), slot, playerId)) {
            sendMessage(player, Lang.MUSIC_CENTER_SLOT_OCCUPIED);
            return;
        }
        DiscRecord targetDisc = discAt(session, slot);
        ItemStack cursor = safeCursor(player);
        MusicCenterMenu.HeldDisc held = menu.heldDisc();
        if (held != null) {
            if (!matchesAny(cursor, held.itemData())) {
                recoverLostManagedCursor(player, menu);
                return;
            }
            handleManagedCursorTop(player, menu, session, slot, click, targetDisc, held);
            return;
        }
        if (click == ClickType.LEFT || click == ClickType.RIGHT) {
            if (isEmpty(cursor)) {
                if (targetDisc == null) {
                    return;
                }
                if (click == ClickType.LEFT) {
                    takeDiscToCursor(player, menu, slot, targetDisc);
                } else {
                    handleLibraryRight(player, menu, session, slot, targetDisc);
                }
                return;
            }
            if (click == ClickType.RIGHT) {
                if (targetDisc != null) {
                    sendMessage(player, Lang.MUSIC_CENTER_TARGET_OCCUPIED);
                    return;
                }
                if (!isSingleSupportedDisc(cursor)) {
                    sendMessage(player, Lang.MUSIC_CENTER_NOT_A_DISC);
                    return;
                }
                startCursorDeposit(player, menu, session, slot);
                return;
            }
            if (targetDisc == null) {
                if (!isSingleSupportedDisc(cursor)) {
                    sendMessage(player, Lang.MUSIC_CENTER_NOT_A_DISC);
                    return;
                }
                startCursorDeposit(player, menu, session, slot);
                return;
            }
            if (!isSingleSupportedDisc(cursor)) {
                sendMessage(player, Lang.MUSIC_CENTER_NOT_A_DISC);
                return;
            }
            startPendingSwap(player, menu, session, slot, targetDisc, cursor);
            return;
        }
        if (click == ClickType.SHIFT_LEFT || click == ClickType.SHIFT_RIGHT) {
            if (!isEmpty(cursor) || targetDisc == null) {
                return;
            }
            startShiftWithdraw(player, menu, session, slot, targetDisc);
            return;
        }
        if (click == ClickType.NUMBER_KEY) {
            if (!isEmpty(cursor) || targetDisc == null) {
                return;
            }
            startNumberKeyExchange(player, menu, session, slot, targetDisc, event.getHotbarButton());
            return;
        }
        if (click == ClickType.DROP || click == ClickType.CONTROL_DROP) {
            if (!isEmpty(cursor) || targetDisc == null) {
                return;
            }
            startDropCenterDisc(player, menu, session, slot, targetDisc);
        }
    }

    private void handleManagedCursorTop(Player player, MusicCenterMenu menu, CenterSession session,
                                        int slot, ClickType click, DiscRecord targetDisc,
                                        MusicCenterMenu.HeldDisc held) {
        MusicCenterMenu.PendingInsert pending = menu.pendingInsert();
        if (held.slot() == slot) {
            if (click != ClickType.LEFT && click != ClickType.RIGHT) {
                return;
            }
            if (pending != null) {
                cancelPendingSwap(player, menu, held, pending);
            } else {
                returnHeldDisc(player, menu, held);
            }
            return;
        }
        if (pending != null) {
            if (click != ClickType.LEFT && click != ClickType.RIGHT) {
                return;
            }
            if (targetDisc != null) {
                sendMessage(player, Lang.MUSIC_CENTER_TARGET_OCCUPIED);
                return;
            }
            startPendingMove(player, menu, session, held, pending, slot);
            return;
        }
        if (click != ClickType.LEFT && click != ClickType.RIGHT) {
            return;
        }
        if (click == ClickType.RIGHT && targetDisc != null) {
            sendMessage(player, Lang.MUSIC_CENTER_TARGET_OCCUPIED);
            return;
        }
        startMoveReservedDisc(player, menu, session, held, slot, targetDisc);
    }

    private void handleBottomClick(InventoryClickEvent event, Player player, MusicCenterMenu menu,
                                   CenterSession session, InventoryView view) {
        ClickType click = event.getClick();
        int slot = event.getSlot();
        MusicCenterMenu.HeldDisc held = menu.heldDisc();
        if (held != null) {
            ItemStack cursor = safeCursor(player);
            if (!matchesAny(cursor, held.itemData())) {
                event.setCancelled(true);
                recoverLostManagedCursor(player, menu);
                return;
            }
            if (click == ClickType.LEFT || click == ClickType.RIGHT) {
                event.setCancelled(true);
                if (slot < 0 || slot >= PLAYER_STORAGE_SLOTS) {
                    return;
                }
                ItemStack target = player.getInventory().getItem(slot);
                if (click == ClickType.RIGHT && !isEmpty(target)) {
                    sendMessage(player, Lang.MUSIC_CENTER_TARGET_OCCUPIED);
                    return;
                }
                MusicCenterMenu.PendingInsert pending = menu.pendingInsert();
                if (pending != null) {
                    startExtractPendingSwap(player, menu, held, pending, slot, target);
                } else {
                    startWithdrawReservedToSlot(player, menu, held, slot, target);
                }
                return;
            }
            if (click == ClickType.SHIFT_LEFT || click == ClickType.SHIFT_RIGHT
                    || click == ClickType.DOUBLE_CLICK) {
                event.setCancelled(true);
                if (click != ClickType.DOUBLE_CLICK) {
                    sendMessage(player, Lang.MUSIC_CENTER_INVALID_ACTION);
                }
                return;
            }
            if (click == ClickType.NUMBER_KEY || click == ClickType.DROP
                    || click == ClickType.CONTROL_DROP || click == ClickType.SWAP_OFFHAND) {
                return;
            }
            event.setCancelled(true);
            return;
        }
        if (click == ClickType.SHIFT_LEFT || click == ClickType.SHIFT_RIGHT) {
            event.setCancelled(true);
            if (slot < 0 || slot >= PLAYER_STORAGE_SLOTS) {
                return;
            }
            ItemStack stack = player.getInventory().getItem(slot);
            if (MusicCenterDiscEligibility.isSupportedDisc(stack)) {
                if (stack.getAmount() != 1) {
                    sendMessage(player, Lang.MUSIC_CENTER_NOT_A_DISC);
                    return;
                }
                startShiftDepositFromBottom(player, menu, session, slot);
            } else {
                quickMoveBottom(player, slot);
            }
            return;
        }
        if (click == ClickType.DOUBLE_CLICK) {
            if (doubleClickTouchesTop(view, player, slot)) {
                event.setCancelled(true);
            }
            return;
        }
        if (click == ClickType.CREATIVE) {
            event.setCancelled(true);
        }
    }

    private boolean doubleClickTouchesTop(InventoryView view, Player player, int slot) {
        Set<Material> topMaterials = new HashSet<>();
        Inventory top = view.getTopInventory();
        for (int i = 0; i < top.getSize(); i++) {
            ItemStack item = top.getItem(i);
            if (item != null && !item.getType().isAir()) {
                topMaterials.add(item.getType());
            }
        }
        ItemStack cursor = safeCursor(player);
        if (!isEmpty(cursor) && topMaterials.contains(cursor.getType())) {
            return true;
        }
        if (slot >= 0 && slot < PLAYER_STORAGE_SLOTS) {
            ItemStack clicked = player.getInventory().getItem(slot);
            return clicked != null && topMaterials.contains(clicked.getType());
        }
        return false;
    }

    private void quickMoveBottom(Player player, int slot) {
        ItemStack source = player.getInventory().getItem(slot);
        if (isEmpty(source)) {
            return;
        }
        int destStart = slot <= 8 ? 9 : 0;
        int destEnd = slot <= 8 ? PLAYER_STORAGE_SLOTS : HOTBAR_SLOTS;
        ItemStack remaining = source.clone();
        int maxStack = remaining.getMaxStackSize();
        for (int i = destStart; i < destEnd && remaining.getAmount() > 0; i++) {
            ItemStack dest = player.getInventory().getItem(i);
            if (!isEmpty(dest) && dest.isSimilar(remaining) && dest.getAmount() < maxStack) {
                int move = Math.min(remaining.getAmount(), maxStack - dest.getAmount());
                dest.setAmount(dest.getAmount() + move);
                remaining.setAmount(remaining.getAmount() - move);
                player.getInventory().setItem(i, dest);
            }
        }
        if (remaining.getAmount() > 0) {
            for (int i = destStart; i < destEnd; i++) {
                ItemStack dest = player.getInventory().getItem(i);
                if (isEmpty(dest)) {
                    player.getInventory().setItem(i, remaining.clone());
                    remaining.setAmount(0);
                    break;
                }
            }
        }
        if (remaining.getAmount() <= 0) {
            player.getInventory().setItem(slot, null);
        } else if (remaining.getAmount() != source.getAmount()) {
            player.getInventory().setItem(slot, remaining);
        }
    }

    private void handleLibraryRight(Player player, MusicCenterMenu menu, CenterSession session, int slot,
                                    DiscRecord disc) {
        if (!matchesRendered(menu, slot, disc.id())) {
            render(menu, player, session);
            sendMessage(player, Lang.MUSIC_CENTER_STALE);
            return;
        }
        Optional<UUID> selected = playback.selectDisc(menu.centerId(), disc.id());
        if (selected.isEmpty()) {
            sendMessage(player, Lang.MUSIC_CENTER_DISC_NOT_FOUND);
            refreshCenter(menu.centerId());
            return;
        }
        refreshCenter(menu.centerId());
    }

    private void takeDiscToCursor(Player player, MusicCenterMenu menu, int slot, DiscRecord disc) {
        ItemStack item;
        try {
            item = MusicCenterItemCodec.deserialize(disc.itemData());
            if (item == null || item.getType().isAir() || item.getAmount() != 1) {
                throw new IllegalArgumentException("Invalid stored disc");
            }
        } catch (RuntimeException e) {
            logger.log(Level.WARNING, "Failed to take music center disc center=" + menu.centerId()
                    + " slot=" + slot, e);
            sendMessage(player, Lang.MUSIC_CENTER_ACTION_FAILED);
            return;
        }
        menu.setHeldDisc(new MusicCenterMenu.HeldDisc(slot, disc.id(), disc.itemData()));
        putReservation(menu.centerId(), slot, new HeldSlot(menu.viewerId(), disc.id()));
        player.setItemOnCursor(item);
        menu.setCursorManaged(true);
        refreshCenter(menu.centerId());
    }

    private void returnHeldDisc(Player player, MusicCenterMenu menu, MusicCenterMenu.HeldDisc held) {
        clearManagedCursor(player, menu);
        removeReservation(menu.centerId(), held.slot(), menu.viewerId(), held.discId());
        menu.clearHeldDisc();
        menu.clearPendingInsert();
        refreshCenter(menu.centerId());
    }

    private void recoverLostManagedCursor(Player player, MusicCenterMenu menu) {
        MusicCenterMenu.HeldDisc held = menu.heldDisc();
        MusicCenterMenu.PendingInsert pending = menu.pendingInsert();
        menu.setCursorManaged(false);
        if (held != null) {
            removeReservation(menu.centerId(), held.slot(), menu.viewerId(), held.discId());
        }
        menu.clearHeldDisc();
        menu.clearPendingInsert();
        sendMessage(player, Lang.MUSIC_CENTER_ACTION_FAILED);
        if (pending != null) {
            resolveLostPendingJournal(player, menu, pending);
        } else {
            refreshCenter(menu.centerId());
        }
    }

    private void resolveLostPendingJournal(Player player, MusicCenterMenu menu, MusicCenterMenu.PendingInsert pending) {
        UUID journalId = pending.journalId();
        manager.submitDatabaseTask("query lost pending journal=" + journalId,
                        () -> manager.repository().findJournal(journalId).map(JournalEntry::state).orElse(null))
                .whenComplete((state, error) -> {
                    Runnable task = () -> {
                        if (error != null || state == null) {
                            logger.warning("Pending replacement journal state is unknown journal=" + journalId
                                    + " error=" + (error == null ? "missing" : error.getMessage()));
                            submitDisputePendingJournal(journalId,
                                    "Pending journal state unknown after lost managed cursor");
                        } else if (state == JournalState.PREPARED) {
                            boolean confirmed = deliverPendingItemConfirmed(player, pending.itemData());
                            if (confirmed) {
                                submitAbortPendingJournal(journalId, "Managed cursor was lost");
                            } else {
                                submitDisputePendingJournal(journalId,
                                        "Managed cursor lost and pending item return was not confirmed");
                            }
                        } else if (state == JournalState.DISPUTED) {
                            logger.warning("Pending replacement journal already disputed journal=" + journalId);
                        } else if (state == JournalState.COMMITTED || state == JournalState.CONFIRMED) {
                            logger.info("Pending replacement journal already confirmed journal=" + journalId);
                        } else if (state == JournalState.ABORTED) {
                            logger.warning("Pending replacement journal was already aborted journal=" + journalId);
                        }
                        refreshCenter(menu.centerId());
                    };
                    if (!manager.scheduleOnGameThread(menu.centerLocation(),
                            "resolve lost pending journal " + journalId, task)) {
                        logger.warning("Failed to schedule lost pending journal resolution journal=" + journalId);
                    }
                });
    }

    private void cancelPendingSwap(Player player, MusicCenterMenu menu, MusicCenterMenu.HeldDisc held,
                                   MusicCenterMenu.PendingInsert pending) {
        if (!menu.tryStartBusy()) {
            sendMessage(player, Lang.MUSIC_CENTER_BUSY);
            return;
        }
        clearManagedCursor(player, menu);
        menu.clearHeldDisc();
        menu.clearPendingInsert();
        removeReservation(menu.centerId(), held.slot(), menu.viewerId(), held.discId());
        boolean confirmed = deliverPendingItemConfirmed(player, pending.itemData());
        String reason = "Swap cancelled";
        Location completionLocation = menu.centerLocation();
        Runnable completion = () -> {
            menu.finishBusy();
            refreshCenter(menu.centerId());
        };
        if (confirmed) {
            submitAbortPendingJournal(pending.journalId(), reason, completionLocation, completion);
        } else {
            sendMessage(player, Lang.MUSIC_CENTER_ITEM_BLOCKED);
            submitDisputePendingJournal(pending.journalId(), reason + ": pending item return failed",
                    completionLocation, completion);
        }
        refreshCenter(menu.centerId());
    }

    private void startPendingSwap(Player player, MusicCenterMenu menu, CenterSession session, int slot,
                                  DiscRecord targetDisc, ItemStack cursor) {
        byte[] cursorData;
        try {
            cursorData = MusicCenterItemCodec.serialize(cursor);
        } catch (RuntimeException e) {
            logger.log(Level.WARNING, "Failed to snapshot pending swap item center=" + menu.centerId(), e);
            sendMessage(player, Lang.MUSIC_CENTER_ACTION_FAILED);
            return;
        }
        UUID playerId = player.getUniqueId();
        if (!claimOperation(menu.centerId(), playerId, "pending swap", slot)
                || !menu.tryStartBusy()) {
            releaseOperationClaims(menu.centerId(), playerId, slot);
            sendMessage(player, menu.isBusy() ? Lang.MUSIC_CENTER_BUSY : Lang.MUSIC_CENTER_SLOT_OCCUPIED);
            return;
        }
        CompletableFuture<ExchangeResult> future = manager.submitDatabaseTask(
                "prepare pending swap center=" + menu.centerId() + " slot=" + slot,
                () -> manager.exchangeService().prepareReplacementDeposit(menu.centerId(), playerId, slot,
                        cursorData, targetDisc.id()));
        future.whenComplete((result, error) -> scheduleCompletion(player, menu, "pending swap", () -> {
            if (error != null || result == null || !result.isSuccess()) {
                menu.finishBusy();
                releaseOperationClaims(menu.centerId(), playerId, slot);
                reportExchangeResult(player, menu, "prepare pending swap", result, error);
                refreshCenter(menu.centerId());
                return;
            }
            JournalEntry journal = result.operation();
            if (!isActiveSession(player, menu) || !isMenuActionAllowed(player, menu)
                    || !player.isOnline() || !matchesAny(player.getItemOnCursor(), cursorData)) {
                menu.finishBusy();
                releaseOperationClaims(menu.centerId(), playerId, slot);
                resolveUnappliedPreparedDeposit(player, journal.id(), cursorData,
                        "Pending swap could not be applied", isActiveSession(player, menu));
                refreshCenter(menu.centerId());
                return;
            }
            ItemStack heldItem;
            try {
                heldItem = MusicCenterItemCodec.deserialize(targetDisc.itemData());
                player.setItemOnCursor(heldItem);
                player.saveData();
            } catch (RuntimeException e) {
                logger.log(Level.SEVERE, "Failed to apply pending swap center=" + menu.centerId()
                        + " player=" + playerId, e);
                try {
                    player.setItemOnCursor(MusicCenterItemCodec.deserialize(cursorData));
                } catch (RuntimeException ignored) {
                    // The cursor snapshot stays in the prepared journal for reconciliation.
                }
                menu.finishBusy();
                releaseOperationClaims(menu.centerId(), playerId, slot);
                submitDisputePendingJournal(journal.id(), "Pending swap apply failed", null, null);
                sendMessage(player, Lang.MUSIC_CENTER_ACTION_FAILED);
                refreshCenter(menu.centerId());
                return;
            }
            menu.setHeldDisc(new MusicCenterMenu.HeldDisc(slot, targetDisc.id(), targetDisc.itemData()));
            menu.setPendingInsert(new MusicCenterMenu.PendingInsert(journal.id(), slot, cursorData));
            putReservation(menu.centerId(), slot, new HeldSlot(playerId, targetDisc.id()));
            menu.setCursorManaged(true);
            menu.finishBusy();
            releaseOperationClaims(menu.centerId(), playerId, slot);
            refreshCenter(menu.centerId());
        }));
    }

    private void startCursorDeposit(Player player, MusicCenterMenu menu, CenterSession session, int slot) {
        UUID playerId = player.getUniqueId();
        if (!claimOperation(menu.centerId(), playerId, "deposit cursor", slot)
                || !menu.tryStartBusy()) {
            releaseOperationClaims(menu.centerId(), playerId, slot);
            sendMessage(player, menu.isBusy() ? Lang.MUSIC_CENTER_BUSY : Lang.MUSIC_CENTER_SLOT_OCCUPIED);
            return;
        }
        CompletableFuture<ExchangeResult> future = manager.playerExchange()
                .depositFromCursor(player, menu.centerId(), slot, menu);
        runOperation(player, menu, "deposit cursor", future, new int[]{slot}, result -> {
            if (result.isSuccess()) {
                refreshCenter(menu.centerId());
            } else {
                refreshCenter(menu.centerId());
            }
        });
    }

    private void startMoveReservedDisc(Player player, MusicCenterMenu menu, CenterSession session,
                                       MusicCenterMenu.HeldDisc held, int targetSlot, DiscRecord targetDisc) {
        UUID playerId = player.getUniqueId();
        int sourceSlot = held.slot();
        if (!claimOperation(menu.centerId(), playerId, "move reserved", sourceSlot, targetSlot)
                || !menu.tryStartBusy()) {
            releaseOperationClaims(menu.centerId(), playerId, sourceSlot, targetSlot);
            sendMessage(player, menu.isBusy() ? Lang.MUSIC_CENTER_BUSY : Lang.MUSIC_CENTER_SLOT_OCCUPIED);
            return;
        }
        long expectedVersion = session.center().stateVersion();
        CompletableFuture<ExchangeResult> future = manager.submitDatabaseTask(
                "move reserved disc center=" + menu.centerId() + " source=" + sourceSlot
                        + " target=" + targetSlot,
                () -> manager.exchangeService().moveDisc(menu.centerId(), expectedVersion, sourceSlot, targetSlot));
        future.whenComplete((result, error) -> scheduleCompletion(player, menu, "move reserved", () -> {
            boolean success = error == null && result != null && result.isSuccess();
            if (!success) {
                menu.finishBusy();
                releaseOperationClaims(menu.centerId(), playerId, sourceSlot, targetSlot);
                reportExchangeResult(player, menu, "move reserved", result, error);
                refreshCenter(menu.centerId());
                return;
            }
            boolean valid = isActiveSession(player, menu) && isMenuActionAllowed(player, menu)
                    && menu.isCursorManaged() && menu.heldDisc() != null
                    && menu.heldDisc().slot() == sourceSlot
                    && menu.heldDisc().discId().equals(held.discId())
                    && matchesAny(player.getItemOnCursor(), held.itemData());
            if (!valid) {
                if (isActiveSession(player, menu)) {
                    clearManagedCursor(player, menu);
                }
                menu.setCursorManaged(false);
                menu.clearHeldDisc();
                menu.clearPendingInsert();
                removeReservation(menu.centerId(), sourceSlot, playerId, held.discId());
                compensateReservedMove(player, menu, sourceSlot, targetSlot, playerId);
                return;
            }
            try {
                if (targetDisc != null) {
                    ItemStack newHeld = MusicCenterItemCodec.deserialize(targetDisc.itemData());
                    player.setItemOnCursor(newHeld);
                    menu.setHeldDisc(new MusicCenterMenu.HeldDisc(sourceSlot, targetDisc.id(),
                            targetDisc.itemData()));
                    putReservation(menu.centerId(), sourceSlot,
                            new HeldSlot(playerId, targetDisc.id()));
                    menu.setCursorManaged(true);
                } else {
                    clearManagedCursor(player, menu);
                    menu.clearHeldDisc();
                    removeReservation(menu.centerId(), sourceSlot, playerId, held.discId());
                }
            } catch (RuntimeException e) {
                logger.log(Level.SEVERE, "Failed to apply reserved move center=" + menu.centerId(), e);
                clearManagedCursor(player, menu);
                menu.setCursorManaged(false);
                menu.clearHeldDisc();
                removeReservation(menu.centerId(), sourceSlot, playerId, held.discId());
                compensateReservedMove(player, menu, sourceSlot, targetSlot, playerId);
                return;
            }
            menu.finishBusy();
            releaseOperationClaims(menu.centerId(), playerId, sourceSlot, targetSlot);
            reportExchangeResult(player, menu, "move reserved", result, error);
            refreshCenter(menu.centerId());
        }));
    }

    private void compensateReservedMove(Player player, MusicCenterMenu menu, int sourceSlot, int targetSlot,
                                        UUID playerId) {
        CenterSession latest = library.findById(menu.centerId()).orElse(null);
        if (latest == null || !latest.isReady() || latest.center() == null
                || latest.center().status() != CenterStatus.ACTIVE) {
            menu.finishBusy();
            releaseOperationClaims(menu.centerId(), playerId, sourceSlot, targetSlot);
            sendMessage(player, Lang.MUSIC_CENTER_ACTION_FAILED);
            refreshCenter(menu.centerId());
            return;
        }
        long currentVersion = latest.center().stateVersion();
        manager.submitDatabaseTask("compensate reserved move center=" + menu.centerId(),
                        () -> manager.exchangeService().moveDisc(menu.centerId(), currentVersion,
                                sourceSlot, targetSlot))
                .whenComplete((compensated, error) -> {
                    Runnable task = () -> {
                        menu.finishBusy();
                        releaseOperationClaims(menu.centerId(), playerId, sourceSlot, targetSlot);
                        if (error != null || compensated == null || !compensated.isSuccess()) {
                            logger.warning("Failed to roll back reserved move center=" + menu.centerId()
                                    + " source=" + sourceSlot + " target=" + targetSlot
                                    + " error=" + (error == null
                                    ? (compensated == null ? "no result" : compensated.status())
                                    : error.getMessage()));
                        } else if (!menu.isClosed()) {
                            sendMessage(player, Lang.MUSIC_CENTER_INVALID_ACTION);
                        }
                        refreshCenter(menu.centerId());
                    };
                    if (!manager.scheduleOnGameThread(menu.centerLocation(),
                            "finish reserved move compensation", task)) {
                        menu.finishBusy();
                        logger.warning("Failed to schedule reserved move compensation center="
                                + menu.centerId());
                    }
                });
    }

    private void startPendingMove(Player player, MusicCenterMenu menu, CenterSession session,
                                  MusicCenterMenu.HeldDisc held, MusicCenterMenu.PendingInsert pending,
                                  int targetSlot) {
        UUID playerId = player.getUniqueId();
        int sourceSlot = held.slot();
        if (!claimOperation(menu.centerId(), playerId, "pending move", sourceSlot, targetSlot)
                || !menu.tryStartBusy()) {
            releaseOperationClaims(menu.centerId(), playerId, sourceSlot, targetSlot);
            sendMessage(player, menu.isBusy() ? Lang.MUSIC_CENTER_BUSY : Lang.MUSIC_CENTER_SLOT_OCCUPIED);
            return;
        }
        CompletableFuture<ExchangeResult> future = manager.playerExchange()
                .movePendingSwap(player, menu.centerId(), sourceSlot, targetSlot, pending.journalId(),
                        held.discId(), menu);
        future.whenComplete((result, error) -> scheduleCompletion(player, menu, "pending move", () -> {
            menu.finishBusy();
            releaseOperationClaims(menu.centerId(), playerId, sourceSlot, targetSlot);
            boolean success = isSuccessResult(result, error);
            reportExchangeResult(player, menu, "pending move", result, error);
            if (menu.isClosed()) {
                finishClosedPendingOutcome(player, menu, result, error);
                refreshCenter(menu.centerId());
                return;
            }
            if (success) {
                if (menu.isCursorManaged() && menu.heldDisc() != null
                        && menu.heldDisc().slot() == sourceSlot
                        && matchesAny(player.getItemOnCursor(), held.itemData())) {
                    clearManagedCursor(player, menu);
                } else {
                    menu.setCursorManaged(false);
                }
                menu.clearHeldDisc();
                menu.clearPendingInsert();
                removeReservation(menu.centerId(), sourceSlot, playerId, held.discId());
            } else if (!isRejectionResult(result, error)) {
                if (menu.isCursorManaged() && menu.heldDisc() != null
                        && matchesAny(player.getItemOnCursor(), held.itemData())) {
                    clearManagedCursor(player, menu);
                } else {
                    menu.setCursorManaged(false);
                }
                menu.clearHeldDisc();
                menu.clearPendingInsert();
                removeReservation(menu.centerId(), sourceSlot, playerId, held.discId());
                submitDisputePendingJournal(pending.journalId(), "Pending move outcome is uncertain");
            }
            refreshCenter(menu.centerId());
        }));
    }

    private void startShiftWithdraw(Player player, MusicCenterMenu menu, CenterSession session, int slot,
                                    DiscRecord disc) {
        if (player.getInventory().firstEmpty() < 0) {
            sendMessage(player, Lang.MUSIC_CENTER_PLAYER_INVENTORY_FULL);
            return;
        }
        UUID playerId = player.getUniqueId();
        if (!claimOperation(menu.centerId(), playerId, "shift withdraw", slot)
                || !menu.tryStartBusy()) {
            releaseOperationClaims(menu.centerId(), playerId, slot);
            sendMessage(player, menu.isBusy() ? Lang.MUSIC_CENTER_BUSY : Lang.MUSIC_CENTER_SLOT_OCCUPIED);
            return;
        }
        boolean wasPlayingCurrent = stopIfCurrentPlaying(menu.centerId(), disc.id());
        CompletableFuture<ExchangeResult> future = manager.playerExchange()
                .withdraw(player, menu.centerId(), slot, menu);
        future.whenComplete((result, error) -> scheduleCompletion(player, menu, "shift withdraw", () -> {
            menu.finishBusy();
            releaseOperationClaims(menu.centerId(), playerId, slot);
            boolean success = error == null && result != null && result.isSuccess();
            reportExchangeResult(player, menu, "shift withdraw", result, error);
            if (!success && wasPlayingCurrent && result != null
                    && result.status() != ExchangeStatus.DISPUTED) {
                resumeDisc(menu.centerId(), disc.id());
            }
            refreshCenter(menu.centerId());
        }));
    }

    private void startShiftDepositFromBottom(Player player, MusicCenterMenu menu, CenterSession session,
                                             int playerSlot) {
        int freeSlot = findFreeLibrarySlot(menu.centerId(), session);
        if (freeSlot < 0) {
            sendMessage(player, Lang.MUSIC_CENTER_LIBRARY_FULL);
            return;
        }
        UUID playerId = player.getUniqueId();
        if (!claimOperation(menu.centerId(), playerId, "shift deposit", freeSlot)
                || !menu.tryStartBusy()) {
            releaseOperationClaims(menu.centerId(), playerId, freeSlot);
            sendMessage(player, menu.isBusy() ? Lang.MUSIC_CENTER_BUSY : Lang.MUSIC_CENTER_SLOT_OCCUPIED);
            return;
        }
        CompletableFuture<ExchangeResult> future = manager.playerExchange()
                .deposit(player, menu.centerId(), playerSlot, freeSlot, menu);
        runOperation(player, menu, "shift deposit", future, new int[]{freeSlot}, result -> {
        });
    }

    private void startNumberKeyExchange(Player player, MusicCenterMenu menu, CenterSession session,
                                        int centerSlot, DiscRecord disc, int hotbarButton) {
        if (hotbarButton < 0 || hotbarButton >= HOTBAR_SLOTS) {
            return;
        }
        ItemStack hotbar = player.getInventory().getItem(hotbarButton);
        UUID playerId = player.getUniqueId();
        if (isEmpty(hotbar)) {
            if (!claimOperation(menu.centerId(), playerId, "hotbar withdraw", centerSlot)
                    || !menu.tryStartBusy()) {
                releaseOperationClaims(menu.centerId(), playerId, centerSlot);
                sendMessage(player, menu.isBusy() ? Lang.MUSIC_CENTER_BUSY : Lang.MUSIC_CENTER_SLOT_OCCUPIED);
                return;
            }
            boolean wasPlayingCurrent = stopIfCurrentPlaying(menu.centerId(), disc.id());
            CompletableFuture<ExchangeResult> future = manager.playerExchange()
                    .withdrawToSlot(player, menu.centerId(), centerSlot, hotbarButton, menu);
            future.whenComplete((result, error) -> scheduleCompletion(player, menu, "hotbar withdraw", () -> {
                menu.finishBusy();
                releaseOperationClaims(menu.centerId(), playerId, centerSlot);
                boolean success = error == null && result != null && result.isSuccess();
                reportExchangeResult(player, menu, "hotbar withdraw", result, error);
                if (!success && wasPlayingCurrent && result != null
                        && result.status() != ExchangeStatus.DISPUTED) {
                    resumeDisc(menu.centerId(), disc.id());
                }
                refreshCenter(menu.centerId());
            }));
            return;
        }
        if (!isSingleSupportedDisc(hotbar)) {
            sendMessage(player, Lang.MUSIC_CENTER_NOT_A_DISC);
            return;
        }
        if (!claimOperation(menu.centerId(), playerId, "hotbar exchange", centerSlot)
                || !menu.tryStartBusy()) {
            releaseOperationClaims(menu.centerId(), playerId, centerSlot);
            sendMessage(player, menu.isBusy() ? Lang.MUSIC_CENTER_BUSY : Lang.MUSIC_CENTER_SLOT_OCCUPIED);
            return;
        }
        boolean wasPlayingCurrent = stopIfCurrentPlaying(menu.centerId(), disc.id());
        CompletableFuture<ExchangeResult> future = manager.playerExchange()
                .exchangeHotbarWithCenter(player, menu.centerId(), centerSlot, hotbarButton, disc.id(), menu);
        future.whenComplete((result, error) -> scheduleCompletion(player, menu, "hotbar exchange", () -> {
            menu.finishBusy();
            releaseOperationClaims(menu.centerId(), playerId, centerSlot);
            boolean success = error == null && result != null && result.isSuccess();
            reportExchangeResult(player, menu, "hotbar exchange", result, error);
            if (!success && wasPlayingCurrent && result != null
                    && result.status() != ExchangeStatus.DISPUTED) {
                resumeDisc(menu.centerId(), disc.id());
            }
            refreshCenter(menu.centerId());
        }));
    }

    private void startWithdrawReservedToSlot(Player player, MusicCenterMenu menu,
                                             MusicCenterMenu.HeldDisc held, int playerSlot,
                                             ItemStack target) {
        UUID playerId = player.getUniqueId();
        int sourceSlot = held.slot();
        boolean emptyTarget = isEmpty(target);
        if (!claimOperation(menu.centerId(), playerId, "withdraw reserved", sourceSlot)
                || !menu.tryStartBusy()) {
            releaseOperationClaims(menu.centerId(), playerId, sourceSlot);
            sendMessage(player, menu.isBusy() ? Lang.MUSIC_CENTER_BUSY : Lang.MUSIC_CENTER_SLOT_OCCUPIED);
            return;
        }
        boolean wasPlayingCurrent = stopIfCurrentPlaying(menu.centerId(), held.discId());
        clearManagedCursor(player, menu);
        CompletableFuture<ExchangeResult> future = emptyTarget
                ? manager.playerExchange().withdrawToSlot(player, menu.centerId(), sourceSlot, playerSlot, menu)
                : manager.playerExchange().withdrawToSlotReplacing(player, menu.centerId(), sourceSlot,
                playerSlot, menu);
        future.whenComplete((result, error) -> scheduleCompletion(player, menu, "withdraw reserved", () -> {
            menu.finishBusy();
            releaseOperationClaims(menu.centerId(), playerId, sourceSlot);
            boolean success = isSuccessResult(result, error);
            boolean rejected = isRejectionResult(result, error);
            reportExchangeResult(player, menu, "withdraw reserved", result, error);
            if (menu.isClosed()) {
                removeReservation(menu.centerId(), sourceSlot, playerId, held.discId());
                menu.setCursorManaged(false);
                menu.clearHeldDisc();
                menu.clearPendingInsert();
                refreshCenter(menu.centerId());
                return;
            }
            if (success || !rejected) {
                if (menu.isCursorManaged() && menu.heldDisc() != null
                        && matchesAny(player.getItemOnCursor(), held.itemData())) {
                    clearManagedCursor(player, menu);
                } else {
                    menu.setCursorManaged(false);
                }
                removeReservation(menu.centerId(), sourceSlot, playerId, held.discId());
                menu.clearHeldDisc();
                menu.clearPendingInsert();
            } else if (isActiveSession(player, menu) && menu.heldDisc() != null
                    && menu.heldDisc().slot() == sourceSlot
                    && menu.heldDisc().discId().equals(held.discId())
                    && isEmpty(player.getItemOnCursor())) {
                try {
                    player.setItemOnCursor(MusicCenterItemCodec.deserialize(held.itemData()));
                    menu.setCursorManaged(true);
                } catch (RuntimeException e) {
                    logger.log(Level.SEVERE, "Failed to restore held cursor center=" + menu.centerId(), e);
                    menu.setCursorManaged(false);
                    removeReservation(menu.centerId(), sourceSlot, playerId, held.discId());
                    menu.clearHeldDisc();
                    menu.clearPendingInsert();
                }
                if (wasPlayingCurrent) {
                    resumeDisc(menu.centerId(), held.discId());
                }
            } else {
                if (isActiveSession(player, menu) && menu.isCursorManaged() && menu.heldDisc() != null
                        && matchesAny(player.getItemOnCursor(), held.itemData())) {
                    clearManagedCursor(player, menu);
                } else {
                    menu.setCursorManaged(false);
                }
                removeReservation(menu.centerId(), sourceSlot, playerId, held.discId());
                menu.clearHeldDisc();
                menu.clearPendingInsert();
                if (wasPlayingCurrent) {
                    resumeDisc(menu.centerId(), held.discId());
                }
            }
            refreshCenter(menu.centerId());
        }));
    }

    private void startExtractPendingSwap(Player player, MusicCenterMenu menu,
                                         MusicCenterMenu.HeldDisc held, MusicCenterMenu.PendingInsert pending,
                                         int playerSlot, ItemStack target) {
        UUID playerId = player.getUniqueId();
        int sourceSlot = held.slot();
        if (!claimOperation(menu.centerId(), playerId, "pending extract", sourceSlot)
                || !menu.tryStartBusy()) {
            releaseOperationClaims(menu.centerId(), playerId, sourceSlot);
            sendMessage(player, menu.isBusy() ? Lang.MUSIC_CENTER_BUSY : Lang.MUSIC_CENTER_SLOT_OCCUPIED);
            return;
        }
        boolean wasPlayingCurrent = stopIfCurrentPlaying(menu.centerId(), held.discId());
        CompletableFuture<ExchangeResult> future = manager.playerExchange()
                .extractPendingSwapToSlot(player, menu.centerId(), sourceSlot, playerSlot,
                        pending.journalId(), held.discId(), menu);
        future.whenComplete((result, error) -> scheduleCompletion(player, menu, "pending extract", () -> {
            menu.finishBusy();
            releaseOperationClaims(menu.centerId(), playerId, sourceSlot);
            boolean success = isSuccessResult(result, error);
            boolean rejected = isRejectionResult(result, error);
            reportExchangeResult(player, menu, "pending extract", result, error);
            boolean consumed = menu.pendingInsert() == null;
            if (menu.isClosed()) {
                if (!consumed) {
                    finishClosedPendingOutcome(player, menu, result, error);
                }
                refreshCenter(menu.centerId());
                return;
            }
            if (consumed || success) {
                if (menu.isCursorManaged() && menu.heldDisc() != null
                        && matchesAny(player.getItemOnCursor(), held.itemData())) {
                    clearManagedCursor(player, menu);
                } else {
                    menu.setCursorManaged(false);
                }
                removeReservation(menu.centerId(), sourceSlot, playerId, held.discId());
                menu.clearHeldDisc();
                menu.clearPendingInsert();
            } else if (rejected) {
                MusicCenterMenu.PendingInsert currentPending = menu.pendingInsert();
                boolean sameState = isActiveSession(player, menu)
                        && menu.heldDisc() != null
                        && menu.heldDisc().slot() == sourceSlot
                        && menu.heldDisc().discId().equals(held.discId())
                        && currentPending != null
                        && currentPending.journalId().equals(pending.journalId());
                if (sameState) {
                    ItemStack cursor = safeCursor(player);
                    if (isEmpty(cursor)) {
                        try {
                            player.setItemOnCursor(MusicCenterItemCodec.deserialize(held.itemData()));
                            menu.setCursorManaged(true);
                        } catch (RuntimeException e) {
                            logger.log(Level.SEVERE, "Failed to restore pending cursor center="
                                    + menu.centerId(), e);
                            menu.setCursorManaged(false);
                            removeReservation(menu.centerId(), sourceSlot, playerId, held.discId());
                            menu.clearHeldDisc();
                            menu.clearPendingInsert();
                        }
                    } else if (!(menu.isCursorManaged()
                            && matchesAny(cursor, held.itemData()))) {
                        menu.setCursorManaged(false);
                        removeReservation(menu.centerId(), sourceSlot, playerId, held.discId());
                        menu.clearHeldDisc();
                        menu.clearPendingInsert();
                    }
                } else {
                    if (menu.isCursorManaged() && menu.heldDisc() != null
                            && matchesAny(player.getItemOnCursor(), held.itemData())) {
                        clearManagedCursor(player, menu);
                    } else {
                        menu.setCursorManaged(false);
                    }
                    removeReservation(menu.centerId(), sourceSlot, playerId, held.discId());
                    menu.clearHeldDisc();
                    menu.clearPendingInsert();
                }
                if (wasPlayingCurrent) {
                    resumeDisc(menu.centerId(), held.discId());
                }
            } else {
                if (menu.isCursorManaged() && menu.heldDisc() != null
                        && matchesAny(player.getItemOnCursor(), held.itemData())) {
                    clearManagedCursor(player, menu);
                } else {
                    menu.setCursorManaged(false);
                }
                removeReservation(menu.centerId(), sourceSlot, playerId, held.discId());
                menu.clearHeldDisc();
                menu.clearPendingInsert();
                submitDisputePendingJournal(pending.journalId(),
                        "Pending extraction outcome is uncertain");
            }
            refreshCenter(menu.centerId());
        }));
    }

    private void startDropPendingSwap(Player player, MusicCenterMenu menu, MusicCenterMenu.HeldDisc held,
                                      MusicCenterMenu.PendingInsert pending) {
        UUID playerId = player.getUniqueId();
        int sourceSlot = held.slot();
        if (!claimOperation(menu.centerId(), playerId, "pending drop", sourceSlot)
                || !menu.tryStartBusy()) {
            releaseOperationClaims(menu.centerId(), playerId, sourceSlot);
            sendMessage(player, menu.isBusy() ? Lang.MUSIC_CENTER_BUSY : Lang.MUSIC_CENTER_SLOT_OCCUPIED);
            return;
        }
        boolean wasPlayingCurrent = stopIfCurrentPlaying(menu.centerId(), held.discId());
        CompletableFuture<ExchangeResult> future = manager.playerExchange()
                .dropPendingSwap(player, menu.centerId(), sourceSlot, pending.journalId(), held.discId(), menu);
        future.whenComplete((result, error) -> scheduleCompletion(player, menu, "pending drop", () -> {
            menu.finishBusy();
            releaseOperationClaims(menu.centerId(), playerId, sourceSlot);
            boolean success = isSuccessResult(result, error);
            boolean rejected = isRejectionResult(result, error);
            reportExchangeResult(player, menu, "pending drop", result, error);
            boolean consumed = menu.pendingInsert() == null;
            if (menu.isClosed()) {
                if (!consumed) {
                    finishClosedPendingOutcome(player, menu, result, error);
                }
                refreshCenter(menu.centerId());
                return;
            }
            if (consumed || success) {
                if (menu.isCursorManaged() && menu.heldDisc() != null
                        && matchesAny(player.getItemOnCursor(), held.itemData())) {
                    clearManagedCursor(player, menu);
                } else {
                    menu.setCursorManaged(false);
                }
                removeReservation(menu.centerId(), sourceSlot, playerId, held.discId());
                menu.clearHeldDisc();
                menu.clearPendingInsert();
            } else if (rejected) {
                if (wasPlayingCurrent) {
                    resumeDisc(menu.centerId(), held.discId());
                }
            } else {
                if (menu.isCursorManaged() && menu.heldDisc() != null
                        && matchesAny(player.getItemOnCursor(), held.itemData())) {
                    clearManagedCursor(player, menu);
                } else {
                    menu.setCursorManaged(false);
                }
                removeReservation(menu.centerId(), sourceSlot, playerId, held.discId());
                menu.clearHeldDisc();
                menu.clearPendingInsert();
                submitDisputePendingJournal(pending.journalId(),
                        "Pending drop outcome is uncertain");
            }
            refreshCenter(menu.centerId());
        }));
    }

    private void startDropReservedDisc(Player player, MusicCenterMenu menu, MusicCenterMenu.HeldDisc held) {
        UUID playerId = player.getUniqueId();
        int sourceSlot = held.slot();
        if (!claimOperation(menu.centerId(), playerId, "reserved drop", sourceSlot)
                || !menu.tryStartBusy()) {
            releaseOperationClaims(menu.centerId(), playerId, sourceSlot);
            sendMessage(player, menu.isBusy() ? Lang.MUSIC_CENTER_BUSY : Lang.MUSIC_CENTER_SLOT_OCCUPIED);
            return;
        }
        boolean wasPlayingCurrent = stopIfCurrentPlaying(menu.centerId(), held.discId());
        CompletableFuture<ExchangeResult> future = manager.playerExchange()
                .dropCenterDisc(player, menu.centerId(), sourceSlot, menu);
        future.whenComplete((result, error) -> scheduleCompletion(player, menu, "reserved drop", () -> {
            menu.finishBusy();
            releaseOperationClaims(menu.centerId(), playerId, sourceSlot);
            boolean success = isSuccessResult(result, error);
            boolean rejected = isRejectionResult(result, error);
            reportExchangeResult(player, menu, "reserved drop", result, error);
            if (menu.isClosed()) {
                removeReservation(menu.centerId(), sourceSlot, playerId, held.discId());
                menu.setCursorManaged(false);
                menu.clearHeldDisc();
                menu.clearPendingInsert();
                refreshCenter(menu.centerId());
                return;
            }
            if (success || !rejected) {
                if (menu.isCursorManaged() && menu.heldDisc() != null
                        && matchesAny(player.getItemOnCursor(), held.itemData())) {
                    clearManagedCursor(player, menu);
                } else {
                    menu.setCursorManaged(false);
                }
                removeReservation(menu.centerId(), sourceSlot, playerId, held.discId());
                menu.clearHeldDisc();
                menu.clearPendingInsert();
            } else if (isActiveSession(player, menu) && menu.heldDisc() != null
                    && menu.heldDisc().slot() == sourceSlot
                    && menu.heldDisc().discId().equals(held.discId())
                    && menu.isCursorManaged()
                    && matchesAny(player.getItemOnCursor(), held.itemData())) {
                if (wasPlayingCurrent) {
                    resumeDisc(menu.centerId(), held.discId());
                }
            } else {
                if (menu.isCursorManaged() && menu.heldDisc() != null
                        && matchesAny(player.getItemOnCursor(), held.itemData())) {
                    clearManagedCursor(player, menu);
                } else {
                    menu.setCursorManaged(false);
                }
                removeReservation(menu.centerId(), sourceSlot, playerId, held.discId());
                menu.clearHeldDisc();
                menu.clearPendingInsert();
            }
            refreshCenter(menu.centerId());
        }));
    }

    private void startDropCenterDisc(Player player, MusicCenterMenu menu, CenterSession session, int slot,
                                     DiscRecord disc) {
        UUID playerId = player.getUniqueId();
        if (!claimOperation(menu.centerId(), playerId, "drop disc", slot)
                || !menu.tryStartBusy()) {
            releaseOperationClaims(menu.centerId(), playerId, slot);
            sendMessage(player, menu.isBusy() ? Lang.MUSIC_CENTER_BUSY : Lang.MUSIC_CENTER_SLOT_OCCUPIED);
            return;
        }
        boolean wasPlayingCurrent = stopIfCurrentPlaying(menu.centerId(), disc.id());
        CompletableFuture<ExchangeResult> future = manager.playerExchange()
                .dropCenterDisc(player, menu.centerId(), slot, menu);
        future.whenComplete((result, error) -> scheduleCompletion(player, menu, "drop disc", () -> {
            menu.finishBusy();
            releaseOperationClaims(menu.centerId(), playerId, slot);
            boolean success = isSuccessResult(result, error);
            boolean rejected = isRejectionResult(result, error);
            reportExchangeResult(player, menu, "drop disc", result, error);
            if (!success && rejected && wasPlayingCurrent) {
                resumeDisc(menu.centerId(), disc.id());
            }
            refreshCenter(menu.centerId());
        }));
    }

    private void handleControlClick(Player player, MusicCenterMenu menu, CenterSession session, int slot) {
        CenterPlaybackStatus status = playback.status(menu.centerId()).orElse(null);
        if (status == null) {
            sendMessage(player, Lang.MUSIC_CENTER_NOT_READY);
            return;
        }
        switch (slot) {
            case MusicCenterMenu.CONTROL_PREVIOUS -> playback.goToPrevious(menu.centerId());
            case MusicCenterMenu.CONTROL_NEXT -> playback.skipToNext(menu.centerId());
            case MusicCenterMenu.CONTROL_PLAY -> {
                if (status.playing()) {
                    playback.stopPlayback(menu.centerId());
                } else {
                    playback.startPlayback(menu.centerId());
                }
            }
            case MusicCenterMenu.CONTROL_SHUFFLE -> playback.setShuffle(menu.centerId(), !status.shuffle());
            case MusicCenterMenu.CONTROL_REPEAT -> playback.setRepeatMode(menu.centerId(),
                    nextRepeat(status.repeatMode()));
            default -> {
                return;
            }
        }
        refreshCenter(menu.centerId());
    }

    private void runOperation(Player player, MusicCenterMenu menu, String action,
                              CompletableFuture<ExchangeResult> future, int[] claimedSlots,
                              Consumer<ExchangeResult> after) {
        if (future == null) {
            menu.finishBusy();
            releaseOperationClaims(menu.centerId(), player.getUniqueId(), claimedSlots);
            sendMessage(player, Lang.MUSIC_CENTER_ACTION_FAILED);
            after.accept(new ExchangeResult(ExchangeStatus.FAILED, null, "No result"));
            return;
        }
        UUID playerId = player.getUniqueId();
        future.whenComplete((result, error) -> scheduleCompletion(player, menu, action, () -> {
            menu.finishBusy();
            releaseOperationClaims(menu.centerId(), playerId, claimedSlots);
            reportExchangeResult(player, menu, action, result, error);
            ExchangeResult effective = error == null && result != null ? result
                    : new ExchangeResult(ExchangeStatus.FAILED, null,
                    error == null ? "No result" : error.getMessage());
            after.accept(effective);
            refreshCenter(menu.centerId());
        }));
    }

    private void reportExchangeResult(Player player, MusicCenterMenu menu, String action,
                                      ExchangeResult result, Throwable error) {
        if (error != null || result == null) {
            logger.log(Level.WARNING, "Music center menu " + action + " failed center=" + menu.centerId()
                    + " player=" + player.getUniqueId(), error);
            if (!menu.isClosed() && player.isOnline()) {
                sendMessage(player, Lang.MUSIC_CENTER_ACTION_FAILED);
            }
            return;
        }
        if (result.isSuccess()) {
            return;
        }
        if (CustomDiscs.isDebugMode()) {
            logger.info("Music center menu " + action + " rejected center=" + menu.centerId()
                    + " player=" + player.getUniqueId() + " status=" + result.status()
                    + " message=" + result.message());
        }
        if (!menu.isClosed() && player.isOnline()) {
            sendExchangeError(player, result.status());
        }
    }

    private void scheduleCompletion(Player player, MusicCenterMenu menu, String action, Runnable task) {
        Location location = menu.centerLocation();
        Runnable wrapped = () -> {
            try {
                task.run();
            } catch (RuntimeException e) {
                logger.log(Level.SEVERE, "Music center menu completion failed action=" + action
                        + " center=" + menu.centerId(), e);
                menu.finishBusy();
            }
        };
        if (!manager.scheduleOnGameThread(location, "finish music center menu " + action, wrapped)) {
            menu.finishBusy();
            logger.warning("Failed to schedule music center menu completion action=" + action
                    + " center=" + menu.centerId() + " player=" + player.getUniqueId());
        }
    }

    private void finishClosedPendingOutcome(Player player, MusicCenterMenu menu, ExchangeResult result,
                                            Throwable error) {
        MusicCenterMenu.HeldDisc held = menu.heldDisc();
        MusicCenterMenu.PendingInsert pending = menu.pendingInsert();
        menu.setCursorManaged(false);
        if (held != null) {
            removeReservation(menu.centerId(), held.slot(), menu.viewerId(), held.discId());
        }
        menu.clearHeldDisc();
        menu.clearPendingInsert();
        if (pending == null || isSuccessResult(result, error)) {
            return;
        }
        if (isRejectionResult(result, error)) {
            if (menu.isDeathDeferred()) {
                deferPendingForRespawn(menu.viewerId(), pending,
                        "Pending operation rejected after death");
            } else {
                returnPendingItemAndResolve(player, pending, "Pending operation rejected after menu closed",
                        false, null, null);
            }
        } else {
            submitDisputePendingJournal(pending.journalId(),
                    "Pending operation outcome is uncertain after menu closed", null, null);
        }
    }

    private void detachSession(Player player, MusicCenterMenu menu, boolean closeInventory) {
        if (menu == null) {
            return;
        }
        menu.markClosed();
        if (menu.isBusy() && menu.pendingInsert() != null) {
            clearManagedCursor(player, menu);
        } else {
            finishDetachedSession(player, menu);
        }
        if (closeInventory && player != null && player.isOnline()
                && player.getOpenInventory().getTopInventory().getHolder() == menu) {
            player.closeInventory();
        }
    }

    private void finishDetachedSession(Player player, MusicCenterMenu menu) {
        MusicCenterMenu.HeldDisc held = menu.heldDisc();
        MusicCenterMenu.PendingInsert pending = menu.pendingInsert();
        clearManagedCursor(player, menu);
        if (held != null) {
            removeReservation(menu.centerId(), held.slot(), menu.viewerId(), held.discId());
        }
        menu.setCursorManaged(false);
        menu.clearHeldDisc();
        menu.clearPendingInsert();
        if (pending != null) {
            boolean confirmed = deliverPendingItemConfirmed(player, pending.itemData());
            if (confirmed) {
                submitAbortPendingJournal(pending.journalId(), "Music center menu closed", null, null);
            } else {
                submitDisputePendingJournal(pending.journalId(),
                        "Music center menu closed and pending item return was not confirmed", null, null);
            }
        }
        refreshCenter(menu.centerId());
    }

    private void returnPendingItemAndResolve(Player player, MusicCenterMenu.PendingInsert pending, String reason,
                                             boolean notifyBlocked, Location location, Runnable after) {
        boolean confirmed = deliverPendingItemConfirmed(player, pending.itemData());
        if (confirmed) {
            submitAbortPendingJournal(pending.journalId(), reason, location, after);
        } else {
            if (notifyBlocked && player != null && player.isOnline()) {
                sendMessage(player, Lang.MUSIC_CENTER_ITEM_BLOCKED);
            }
            submitDisputePendingJournal(pending.journalId(), reason + ": pending item return failed",
                    location, after);
        }
    }

    private void submitAbortPendingJournal(UUID journalId, String reason) {
        submitAbortPendingJournal(journalId, reason, null, null);
    }

    private void submitAbortPendingJournal(UUID journalId, String reason, Location location, Runnable after) {
        manager.submitDatabaseTask("abort pending replacement journal=" + journalId,
                        () -> manager.exchangeService().abortPreparedDeposit(journalId, reason))
                .whenComplete((result, error) -> {
                    if (error != null || result == null || !result.isSuccess()) {
                        logger.warning("Failed to abort pending replacement journal=" + journalId
                                + ": " + (error == null ? (result == null ? "no result" : result.status())
                                : error.getMessage()));
                    }
                    runAfter(location, after);
                });
    }

    private void submitDisputePendingJournal(UUID journalId, String reason) {
        submitDisputePendingJournal(journalId, reason, null, null);
    }

    private void submitDisputePendingJournal(UUID journalId, String reason, Location location, Runnable after) {
        manager.submitDatabaseTask("dispute pending replacement journal=" + journalId,
                        () -> manager.exchangeService().disputeOperation(journalId, reason))
                .whenComplete((result, error) -> {
                    if (error != null || result == null) {
                        logger.warning("Failed to dispute pending replacement journal=" + journalId
                                + ": " + (error == null ? "no result" : error.getMessage()));
                    }
                    runAfter(location, after);
                });
    }

    private void runAfter(Location location, Runnable after) {
        if (after == null) {
            return;
        }
        if (location != null && manager.scheduleOnGameThread(location, "continue menu cleanup", after)) {
            return;
        }
        logger.warning("Failed to schedule menu cleanup continuation");
    }

    boolean deliverPendingItemConfirmed(Player player, byte[] itemData) {
        if (!isCurrentPlayer(player)) {
            return false;
        }
        ItemStack stack;
        try {
            stack = MusicCenterItemCodec.deserialize(itemData);
            if (stack == null || stack.getType().isAir() || stack.getAmount() != 1) {
                return false;
            }
        } catch (RuntimeException e) {
            logger.log(Level.SEVERE, "Failed to restore pending item player=" + player.getUniqueId(), e);
            return false;
        }
        try {
            Map<Integer, ItemStack> leftover = player.getInventory().addItem(stack);
            if (!leftover.isEmpty()) {
                Location location = player.getLocation();
                for (ItemStack remaining : leftover.values()) {
                    if (remaining == null || remaining.getType().isAir() || remaining.getAmount() <= 0) {
                        continue;
                    }
                    Item dropped = player.getWorld().dropItemNaturally(location, remaining);
                    if (dropped == null || !dropped.isValid() || dropped.isDead()) {
                        return false;
                    }
                }
            }
            if (!isCurrentPlayer(player)) {
                return false;
            }
            player.saveData();
            return true;
        } catch (RuntimeException e) {
            logger.log(Level.SEVERE, "Failed to deliver pending item player=" + player.getUniqueId(), e);
            return false;
        }
    }

    private void clearManagedCursor(Player player, MusicCenterMenu menu) {
        MusicCenterMenu.HeldDisc held = menu.heldDisc();
        boolean managed = menu.isCursorManaged();
        if (held == null || !isCurrentPlayer(player)) {
            menu.setCursorManaged(false);
            return;
        }
        try {
            ItemStack cursor = player.getItemOnCursor();
            if (managed && matchesAny(cursor, held.itemData())) {
                player.setItemOnCursor(null);
            }
            menu.setCursorManaged(false);
        } catch (RuntimeException e) {
            logger.log(Level.WARNING, "Failed to clear managed cursor player=" + player.getUniqueId(), e);
        }
    }

    void consumeMaterializedCursor(MusicCenterMenu menu) {
        if (menu == null) {
            return;
        }
        MusicCenterMenu.HeldDisc held = menu.heldDisc();
        if (held != null) {
            removeReservation(menu.centerId(), held.slot(), menu.viewerId(), held.discId());
        }
        menu.setCursorManaged(false);
        menu.clearHeldDisc();
        menu.clearPendingInsert();
    }

    private boolean isCurrentPlayer(Player player) {
        if (player == null || !player.isOnline()) {
            return false;
        }
        return playerLookup.apply(player.getUniqueId()) == player;
    }

    boolean isActiveSession(Player player, MusicCenterMenu menu) {
        if (player == null || menu == null || !player.isOnline() || menu.isClosed()) {
            return false;
        }
        return menusByPlayer.get(player.getUniqueId()) == menu
                && player.getOpenInventory().getTopInventory().getHolder() == menu;
    }

    boolean isMenuActionAllowed(Player player, MusicCenterMenu menu) {
        if (player == null || menu == null || !manager.isAvailable()
                || !manager.isCenterInstanceIntact(menu.centerId())) {
            return false;
        }
        MusicCenterAccessService accessService = manager.accessService();
        if (accessService == null) {
            return false;
        }
        return accessService.check(player, menu.centerLocation()).allowed();
    }

    private boolean inventoryContains(Player player, byte[] itemData) {
        if (player == null) {
            return false;
        }
        for (int slot = 0; slot < PLAYER_STORAGE_SLOTS; slot++) {
            ItemStack stack = player.getInventory().getItem(slot);
            if (matchesAny(stack, itemData)) {
                return true;
            }
        }
        return matchesAny(player.getInventory().getItemInOffHand(), itemData);
    }

    private void resolveUnappliedPreparedDeposit(Player player, UUID journalId, byte[] itemData, String reason,
                                                 boolean preserveCursor) {
        if (!isCurrentPlayer(player)) {
            submitDisputePendingJournal(journalId, reason + ": player is offline or replaced", null, null);
            return;
        }
        if (matchesAny(player.getItemOnCursor(), itemData)) {
            if (preserveCursor) {
                submitAbortPendingJournal(journalId, reason, null, null);
                return;
            }
            submitDisputePendingJournal(journalId, reason
                    + ": cursor item belongs to an inactive session", null, null);
            return;
        }
        if (inventoryContains(player, itemData)) {
            try {
                player.saveData();
                submitAbortPendingJournal(journalId, reason, null, null);
            } catch (RuntimeException e) {
                logger.log(Level.SEVERE, "Failed to save returned pending item player="
                        + player.getUniqueId(), e);
                submitDisputePendingJournal(journalId, reason + ": player data save failed", null, null);
            }
            return;
        }
        submitDisputePendingJournal(journalId, reason + ": pending item location is unknown", null, null);
    }

    private static boolean isSuccessResult(ExchangeResult result, Throwable error) {
        return error == null && result != null && result.isSuccess();
    }

    private static boolean isRejectionResult(ExchangeResult result, Throwable error) {
        return error == null && result != null && result.status() != ExchangeStatus.OK
                && result.status() != ExchangeStatus.DISPUTED
                && result.status() != ExchangeStatus.FAILED;
    }

    private void resumeDisc(UUID centerId, UUID discId) {
        if (!manager.isCenterInstanceIntact(centerId)) {
            return;
        }
        playback.selectDisc(centerId, discId);
    }

    private boolean stopIfCurrentPlaying(UUID centerId, UUID discId) {
        CenterPlaybackStatus status = playback.status(centerId).orElse(null);
        if (status == null || !status.playing() || status.currentDiscId() == null
                || !status.currentDiscId().equals(discId)) {
            return false;
        }
        playback.stopPlayback(centerId);
        return true;
    }

    private int findFreeLibrarySlot(UUID centerId, CenterSession session) {
        boolean[] occupied = new boolean[MusicCenterRepository.SLOT_COUNT];
        for (DiscRecord disc : session.discs()) {
            if (disc.slot() >= 0 && disc.slot() < occupied.length) {
                occupied[disc.slot()] = true;
            }
        }
        for (int slot = 0; slot < occupied.length; slot++) {
            if (!occupied[slot] && !isSlotReservedOrClaimed(centerId, slot)) {
                return slot;
            }
        }
        return -1;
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

    void render(MusicCenterMenu menu, Player player, CenterSession session) {
        render(menu, player, session, playback, logger, reservedSlotsFor(menu), guiConfig);
    }

    static void render(MusicCenterMenu menu, Player player, CenterSession session,
                       MusicCenterPlaybackManager playback, Logger logger) {
        render(menu, player, session, playback, logger, Set.of(), MusicCenterGuiConfig.defaults());
    }

    static void render(MusicCenterMenu menu, Player player, CenterSession session,
                       MusicCenterPlaybackManager playback, Logger logger, Set<Integer> reservedSlots) {
        render(menu, player, session, playback, logger, reservedSlots, MusicCenterGuiConfig.defaults());
    }

    static void render(MusicCenterMenu menu, Player player, CenterSession session,
                       MusicCenterPlaybackManager playback, Logger logger, Set<Integer> reservedSlots,
                       MusicCenterGuiConfig config) {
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

        UUID currentId = status.currentDiscId();
        int currentIndex = currentId == null ? -1 : status.order().indexOf(currentId);
        int position = currentIndex < 0 ? 0 : currentIndex + 1;
        int total = status.order().size();
        String currentTitle = currentTitle(status, discsById, logger, config);
        Map<String, String> placeholders = placeholders(config, status, currentTitle, position, total);
        Set<String> missingPlaceholders = missingPlaceholders(currentTitle, position, total);

        for (DiscRecord disc : discs) {
            if (!MusicCenterMenu.isLibrarySlot(disc.slot())) {
                continue;
            }
            MusicCenterMenu.HeldDisc held = menu.heldDisc();
            if (held != null && held.slot() == disc.slot()) {
                MusicCenterMenu.PendingInsert pending = menu.pendingInsert();
                if (pending != null && pending.slot() == disc.slot()) {
                    ItemStack pendingDisplay = renderPendingItem(pending.itemData(), logger, config);
                    if (pendingDisplay != null) {
                        inventory.setItem(disc.slot(), pendingDisplay);
                    }
                }
                continue;
            }
            boolean reserved = reservedSlots.contains(disc.slot());
            ItemStack display = renderDisc(disc, status.playing(), currentId, reserved, logger, config);
            inventory.setItem(disc.slot(), display);
        }
        inventory.setItem(MusicCenterMenu.CONTROL_SHUFFLE,
                controlItem(config, status.shuffle()
                        ? MusicCenterGuiConfig.ControlState.SHUFFLE_ON
                        : MusicCenterGuiConfig.ControlState.SHUFFLE_OFF,
                        placeholders, missingPlaceholders));
        inventory.setItem(MusicCenterMenu.CONTROL_PREVIOUS,
                controlItem(config, MusicCenterGuiConfig.ControlState.PREVIOUS,
                        placeholders, missingPlaceholders));
        inventory.setItem(MusicCenterMenu.CONTROL_PLAY,
                controlItem(config, status.playing()
                        ? MusicCenterGuiConfig.ControlState.STOP
                        : MusicCenterGuiConfig.ControlState.PLAY,
                        placeholders, missingPlaceholders));
        inventory.setItem(MusicCenterMenu.CONTROL_NEXT,
                controlItem(config, MusicCenterGuiConfig.ControlState.NEXT,
                        placeholders, missingPlaceholders));
        inventory.setItem(MusicCenterMenu.CONTROL_REPEAT,
                controlItem(config, repeatState(status.repeatMode()), placeholders, missingPlaceholders));
    }

    private static String currentTitle(CenterPlaybackStatus status, Map<UUID, DiscRecord> discsById, Logger logger,
                                       MusicCenterGuiConfig config) {
        UUID currentId = status.currentDiscId();
        if (currentId == null) {
            return null;
        }
        String title = status.currentTitle();
        if (title != null && !title.isBlank()) {
            return title;
        }
        DiscRecord disc = discsById.get(currentId);
        return disc == null ? config.disc().unknownTitle() : discTitle(disc, logger, config);
    }

    private static Map<String, String> placeholders(MusicCenterGuiConfig config, CenterPlaybackStatus status,
                                                    String currentTitle, int position, int total) {
        MusicCenterGuiConfig.Labels labels = config.labels();
        Map<String, String> placeholders = new HashMap<>();
        placeholders.put("%state%", status.shuffle() ? labels.modeEnabled() : labels.modeDisabled());
        placeholders.put("%mode_off%", labels.repeatOff());
        placeholders.put("%mode_all%", labels.repeatAll());
        placeholders.put("%mode_one%", labels.repeatOne());
        placeholders.put("%mode%", switch (status.repeatMode()) {
            case OFF -> labels.repeatOff();
            case QUEUE -> labels.repeatAll();
            case ONE -> labels.repeatOne();
        });
        if (currentTitle != null) {
            placeholders.put("%title%", currentTitle);
        }
        if (position > 0 && total > 0) {
            placeholders.put("%position%", Integer.toString(position));
            placeholders.put("%total%", Integer.toString(total));
        }
        return placeholders;
    }

    private static Set<String> missingPlaceholders(String currentTitle, int position, int total) {
        Set<String> missing = new HashSet<>();
        if (currentTitle == null) {
            missing.add("%title%");
        }
        if (position <= 0 || total <= 0) {
            missing.add("%position%");
            missing.add("%total%");
        }
        return missing;
    }

    private static MusicCenterGuiConfig.ControlState repeatState(RepeatMode mode) {
        return switch (mode) {
            case OFF -> MusicCenterGuiConfig.ControlState.REPEAT_OFF;
            case QUEUE -> MusicCenterGuiConfig.ControlState.REPEAT_ALL;
            case ONE -> MusicCenterGuiConfig.ControlState.REPEAT_ONE;
        };
    }

    private static ItemStack controlItem(MusicCenterGuiConfig config, MusicCenterGuiConfig.ControlState state,
                                         Map<String, String> placeholders, Set<String> missingPlaceholders) {
        MusicCenterGuiConfig.ItemTemplate template = config.item(state);
        ItemStack item = new ItemStack(template.material());
        ItemMeta meta = item.getItemMeta();
        if (meta == null) {
            return item;
        }
        applyControlMeta(meta, template, placeholders, missingPlaceholders);
        item.setItemMeta(meta);
        return item;
    }

    static void applyControlMeta(ItemMeta meta, MusicCenterGuiConfig.ItemTemplate template,
                                 Map<String, String> placeholders, Set<String> missingPlaceholders) {
        String name = resolveText(template.name(), placeholders, missingPlaceholders, false);
        if (!name.isEmpty()) {
            meta.displayName(component(name));
        }
        applyModel(meta, template.itemModel(), template.customModelData());
        List<Component> lore = new ArrayList<>();
        for (String line : template.lore()) {
            String resolved = resolveText(line, placeholders, missingPlaceholders, true);
            if (resolved != null) {
                lore.add(component(resolved));
            }
        }
        meta.lore(lore);
        if (template.glint()) {
            meta.setEnchantmentGlintOverride(true);
        }
    }

    static void applyModel(ItemMeta meta, NamespacedKey itemModel,
                           MusicCenterGuiConfig.CustomModelDataValue customModelData) {
        if (itemModel != null) {
            meta.setItemModel(itemModel);
        }
        if (customModelData != null) {
            applyCustomModelData(meta, customModelData);
        }
    }

    private static void applyCustomModelData(ItemMeta meta, MusicCenterGuiConfig.CustomModelDataValue value) {
        CustomModelDataComponent component = meta.getCustomModelDataComponent();
        boolean hasComponentData = !component.getFloats().isEmpty()
                || !component.getFlags().isEmpty()
                || !component.getStrings().isEmpty()
                || !component.getColors().isEmpty();
        if (value.number() != null) {
            if (!hasComponentData) {
                meta.setCustomModelData(value.number());
                return;
            }
            List<Float> floats = new ArrayList<>(component.getFloats());
            if (floats.isEmpty()) {
                floats.add(value.number().floatValue());
            } else {
                floats.set(0, value.number().floatValue());
            }
            component.setFloats(floats);
        } else {
            List<String> strings = new ArrayList<>(component.getStrings());
            if (strings.isEmpty()) {
                strings.add(value.text());
            } else {
                strings.set(0, value.text());
            }
            component.setStrings(strings);
        }
        meta.setCustomModelDataComponent(component);
    }

    private static String resolveText(String template, Map<String, String> placeholders, Set<String> missing,
                                      boolean skipWhenMissing) {
        Matcher matcher = PLACEHOLDER_PATTERN.matcher(template);
        StringBuilder result = new StringBuilder();
        while (matcher.find()) {
            String token = matcher.group();
            String replacement = placeholders.get(token);
            if (replacement != null) {
                matcher.appendReplacement(result, Matcher.quoteReplacement(replacement));
            } else if (missing.contains(token)) {
                if (skipWhenMissing) {
                    return null;
                }
                matcher.appendReplacement(result, "");
            } else {
                matcher.appendReplacement(result, Matcher.quoteReplacement(token));
            }
        }
        matcher.appendTail(result);
        return result.toString();
    }

    private static ItemStack renderPendingItem(byte[] itemData, Logger logger, MusicCenterGuiConfig config) {
        try {
            ItemStack stored = MusicCenterItemCodec.deserialize(itemData);
            if (stored == null || stored.getType().isAir()) {
                throw new IllegalArgumentException("Empty pending item");
            }
            ItemStack copy = applyDiscDisplayOverrides(stored.clone(), config);
            applyDiscHints(copy, false, false, config);
            return copy;
        } catch (RuntimeException e) {
            logger.log(Level.WARNING, "Failed to render pending music center item", e);
            return null;
        }
    }

    private static ItemStack renderDisc(DiscRecord disc, boolean playing, UUID currentDiscId, boolean reserved,
                                        Logger logger, MusicCenterGuiConfig config) {
        ItemStack copy;
        try {
            ItemStack stored = MusicCenterItemCodec.deserialize(disc.itemData());
            if (stored == null || stored.getType().isAir()) {
                throw new IllegalArgumentException("Empty stored disc");
            }
            copy = applyDiscDisplayOverrides(stored.clone(), config);
        } catch (RuntimeException e) {
            copy = new ItemStack(Material.BARRIER);
            ItemMeta fallbackMeta = copy.getItemMeta();
            if (fallbackMeta != null) {
                fallbackMeta.displayName(component(config.disc().unknownTitle()));
                copy.setItemMeta(fallbackMeta);
            }
            return copy;
        }
        boolean currentPlaying = playing && disc.id().equals(currentDiscId);
        applyDiscHints(copy, currentPlaying, reserved, config);
        return copy;
    }

    private static ItemStack applyDiscDisplayOverrides(ItemStack original, MusicCenterGuiConfig config) {
        MusicCenterGuiConfig.DiscTemplate disc = config.disc();
        ItemStack copy = original;
        if (disc.material() != null && copy.getType() != disc.material()) {
            ItemStack converted = new ItemStack(disc.material(), copy.getAmount());
            ItemMeta originalMeta = copy.getItemMeta();
            if (originalMeta != null) {
                try {
                    converted.setItemMeta(originalMeta);
                } catch (RuntimeException ignored) {
                    // The material override wins; display fields below are still applied to the copy.
                }
            }
            copy = converted;
        }
        ItemMeta meta = copy.getItemMeta();
        if (meta == null) {
            return copy;
        }
        if (applyDiscMeta(meta, disc)) {
            copy.setItemMeta(meta);
        }
        return copy;
    }

    static boolean applyDiscMeta(ItemMeta meta, MusicCenterGuiConfig.DiscTemplate disc) {
        boolean changed = false;
        if (disc.name() != null) {
            meta.displayName(component(disc.name()));
            changed = true;
        }
        if (disc.itemModel() != null) {
            meta.setItemModel(disc.itemModel());
            changed = true;
        }
        if (disc.customModelData() != null) {
            applyCustomModelData(meta, disc.customModelData());
            changed = true;
        }
        if (!disc.lore().isEmpty()) {
            List<Component> overrideLore = new ArrayList<>();
            for (String line : disc.lore()) {
                overrideLore.add(component(line));
            }
            meta.lore(overrideLore);
            changed = true;
        }
        return changed;
    }

    private static void applyDiscHints(ItemStack copy, boolean currentPlaying, boolean reserved,
                                       MusicCenterGuiConfig config) {
        ItemMeta meta = copy.getItemMeta();
        if (meta == null) {
            return;
        }
        List<Component> lore = new ArrayList<>();
        if (meta.lore() != null) {
            lore.addAll(meta.lore());
        }
        if (currentPlaying && !config.disc().currentMark().isEmpty()) {
            lore.add(component(config.disc().currentMark()));
        }
        if (reserved && !config.disc().reservedMark().isEmpty()) {
            lore.add(component(config.disc().reservedMark()));
        }
        for (String hint : config.disc().hints()) {
            lore.add(component(hint));
        }
        meta.lore(lore);
        if (currentPlaying) {
            meta.setEnchantmentGlintOverride(config.disc().currentGlint());
        }
        copy.setItemMeta(meta);
    }

    private static String discTitle(DiscRecord disc, Logger logger, MusicCenterGuiConfig config) {
        try {
            ItemStack stack = MusicCenterItemCodec.deserialize(disc.itemData());
            if (stack == null || stack.getType().isAir()) {
                return config.disc().unknownTitle();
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
        return config.disc().unknownTitle();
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

    private boolean matchesRendered(MusicCenterMenu menu, int slot, UUID expectedDiscId) {
        UUID rendered = menu.renderedDiscIds().get(slot);
        return Objects.equals(rendered, expectedDiscId);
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

    private void putReservation(UUID centerId, int slot, HeldSlot reservation) {
        reservations.computeIfAbsent(centerId, key -> new HashMap<>()).put(slot, reservation);
    }

    private void removeReservation(UUID centerId, int slot, UUID ownerId, UUID discId) {
        Map<Integer, HeldSlot> bySlot = reservations.get(centerId);
        if (bySlot == null) {
            return;
        }
        HeldSlot current = bySlot.get(slot);
        if (current != null && current.ownerId().equals(ownerId) && current.discId().equals(discId)) {
            bySlot.remove(slot);
        }
        if (bySlot.isEmpty()) {
            reservations.remove(centerId);
        }
    }

    private boolean claimOperation(UUID centerId, UUID ownerId, String action, int... slots) {
        Map<Integer, OperationClaim> bySlot = operations.computeIfAbsent(centerId, key -> new HashMap<>());
        for (int slot : slots) {
            if (bySlot.containsKey(slot) || isReservedByOther(centerId, slot, ownerId)) {
                return false;
            }
        }
        for (int slot : slots) {
            bySlot.put(slot, new OperationClaim(ownerId, action));
        }
        return true;
    }

    private void releaseOperationClaims(UUID centerId, UUID ownerId, int... slots) {
        Map<Integer, OperationClaim> bySlot = operations.get(centerId);
        if (bySlot == null) {
            return;
        }
        for (int slot : slots) {
            OperationClaim claim = bySlot.get(slot);
            if (claim != null && claim.ownerId().equals(ownerId)) {
                bySlot.remove(slot);
            }
        }
        if (bySlot.isEmpty()) {
            operations.remove(centerId);
        }
    }

    private boolean isReservedByOther(UUID centerId, int slot, UUID viewerId) {
        Map<Integer, HeldSlot> bySlot = reservations.get(centerId);
        if (bySlot == null) {
            return false;
        }
        HeldSlot reservation = bySlot.get(slot);
        return reservation != null && !reservation.ownerId().equals(viewerId);
    }

    private boolean isSlotLockedByOther(UUID centerId, int slot, UUID viewerId) {
        if (isReservedByOther(centerId, slot, viewerId)) {
            return true;
        }
        Map<Integer, OperationClaim> bySlot = operations.get(centerId);
        if (bySlot == null) {
            return false;
        }
        OperationClaim claim = bySlot.get(slot);
        return claim != null && !claim.ownerId().equals(viewerId);
    }

    private boolean isSlotReservedOrClaimed(UUID centerId, int slot) {
        Map<Integer, HeldSlot> res = reservations.get(centerId);
        if (res != null && res.containsKey(slot)) {
            return true;
        }
        Map<Integer, OperationClaim> ops = operations.get(centerId);
        return ops != null && ops.containsKey(slot);
    }

    private Set<Integer> reservedSlotsFor(MusicCenterMenu menu) {
        Set<Integer> slots = new HashSet<>();
        Map<Integer, HeldSlot> reserved = reservations.get(menu.centerId());
        if (reserved != null) {
            for (Map.Entry<Integer, HeldSlot> entry : reserved.entrySet()) {
                if (!entry.getValue().ownerId().equals(menu.viewerId())) {
                    slots.add(entry.getKey());
                }
            }
        }
        Map<Integer, OperationClaim> claimed = operations.get(menu.centerId());
        if (claimed != null) {
            for (Map.Entry<Integer, OperationClaim> entry : claimed.entrySet()) {
                if (!entry.getValue().ownerId().equals(menu.viewerId())) {
                    slots.add(entry.getKey());
                }
            }
        }
        return slots;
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
        Player player = plugin.getServer().getPlayer(menu.viewerId());
        if (player != null) {
            detachSession(player, menu, true);
        } else if (menu.isBusy() && menu.pendingInsert() != null) {
            menu.markClosed();
            menu.setCursorManaged(false);
        } else {
            finishDetachedSession(null, menu);
        }
    }

    private void removeMenu(MusicCenterMenu menu) {
        menusByPlayer.remove(menu.viewerId(), menu);
    }

    private static boolean isSingleSupportedDisc(ItemStack stack) {
        return MusicCenterDiscEligibility.isSupportedDisc(stack) && stack.getAmount() == 1;
    }

    private static boolean isEmpty(ItemStack stack) {
        return stack == null || stack.getType().isAir();
    }

    private static ItemStack safeCursor(Player player) {
        try {
            return player.getItemOnCursor();
        } catch (RuntimeException e) {
            return null;
        }
    }

    private static boolean matchesAny(ItemStack stack, byte[] snapshot) {
        if (snapshot == null) {
            return isEmpty(stack);
        }
        if (isEmpty(stack)) {
            return false;
        }
        try {
            return Arrays.equals(MusicCenterItemCodec.serialize(stack), snapshot);
        } catch (RuntimeException e) {
            return false;
        }
    }

    private void sendMessage(Player player, Lang lang, String... replacements) {
        player.sendMessage(component(Lang.PREFIX.forPlayer(player) + apply(player, lang, replacements)));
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

    private record HeldSlot(UUID ownerId, UUID discId) {
    }

    private record DeferredPendingReturn(UUID journalId, byte[] itemData, String reason) {
        DeferredPendingReturn {
            Objects.requireNonNull(journalId, "journalId");
            Objects.requireNonNull(itemData, "itemData");
            itemData = itemData.clone();
        }

        @Override
        public byte[] itemData() {
            return itemData.clone();
        }
    }

    private record OperationClaim(UUID ownerId, String action) {
    }
}
