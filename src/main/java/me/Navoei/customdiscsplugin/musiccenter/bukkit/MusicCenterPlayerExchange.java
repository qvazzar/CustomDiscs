package me.Navoei.customdiscsplugin.musiccenter.bukkit;

import me.Navoei.customdiscsplugin.integration.MusicCenterAccessService;
import me.Navoei.customdiscsplugin.musiccenter.ExchangeResult;
import me.Navoei.customdiscsplugin.musiccenter.ExchangeStatus;
import me.Navoei.customdiscsplugin.musiccenter.JournalEntry;
import me.Navoei.customdiscsplugin.musiccenter.JournalItem;
import me.Navoei.customdiscsplugin.musiccenter.MusicCenterExchangeService;
import me.Navoei.customdiscsplugin.musiccenter.MusicCenterRepository;

import org.bukkit.Bukkit;
import org.bukkit.Location;
import org.bukkit.entity.Item;
import org.bukkit.entity.Player;
import org.bukkit.inventory.ItemStack;

import java.util.Arrays;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.Function;
import java.util.logging.Level;
import java.util.logging.Logger;

/**
 * Game-thread adapter of the music center exchange protocol for player inventories.
 * <p>
 * Confirmation order used by deposits:
 * <ol>
 *     <li>prepare the journal entry and reserve the center slot in SQLite;</li>
 *     <li>verify the center instance, chunk and player inventory in the game thread;</li>
 *     <li>remove the disc from the player inventory and save the player data to disk;</li>
 *     <li>confirm the deposit in SQLite.</li>
 * </ol>
 * Withdrawals:
 * <ol>
 *     <li>verify the player is online and reserve a free inventory slot;</li>
 *     <li>remove and retire the disc in SQLite, keeping a prepared journal entry;</li>
 *     <li>put the disc into the player inventory and save the player data to disk;</li>
 *     <li>confirm the withdrawal in SQLite.</li>
 * </ol>
 * A crash before step 4 leaves a prepared journal entry. On startup the entry becomes disputed and its item ids are
 * blocked; the operation is never retried or reissued automatically. A reliable refusal before the player inventory
 * mutation (center gone, player left, full or overwritten slot) rolls the journal back transactionally.
 */
public final class MusicCenterPlayerExchange {

    private final MusicCenterManager manager;
    private final MusicCenterExchangeService exchange;
    private final Logger logger;
    private final Function<UUID, Player> playerLookup;
    private static final int PLAYER_STORAGE_SLOT_COUNT = 36;

    private final Set<UUID> busyPlayers = ConcurrentHashMap.newKeySet();
    private final ConcurrentHashMap<UUID, Player> activePlayers = new ConcurrentHashMap<>();

    MusicCenterPlayerExchange(MusicCenterManager manager, MusicCenterExchangeService exchange, Logger logger) {
        this(manager, exchange, logger, Bukkit::getPlayer);
    }

    MusicCenterPlayerExchange(MusicCenterManager manager, MusicCenterExchangeService exchange, Logger logger,
                              Function<UUID, Player> playerLookup) {
        this.manager = Objects.requireNonNull(manager, "manager");
        this.exchange = Objects.requireNonNull(exchange, "exchange");
        this.logger = Objects.requireNonNull(logger, "logger");
        this.playerLookup = Objects.requireNonNull(playerLookup, "playerLookup");
    }

    /**
     * Moves one complete music disc from a player inventory slot into a center slot.
     *
     * @apiNote Call from the game thread that owns the player. The returned future completes on the game thread,
     * except when the region scheduler rejects the completion callback; then it completes with a failure result and
     * releases the player lock immediately.
     */
    public CompletableFuture<ExchangeResult> deposit(Player player, UUID centerId, int playerSlot, int centerSlot) {
        return depositInternal(player, centerId, playerSlot, centerSlot, null);
    }

    public CompletableFuture<ExchangeResult> deposit(Player player, UUID centerId, int playerSlot, int centerSlot,
                                                     MusicCenterMenu expectedMenu) {
        return depositInternal(player, centerId, playerSlot, centerSlot, expectedMenu);
    }

    private CompletableFuture<ExchangeResult> depositInternal(Player player, UUID centerId, int playerSlot,
                                                              int centerSlot, MusicCenterMenu expectedMenu) {
        Objects.requireNonNull(player, "player");
        Objects.requireNonNull(centerId, "centerId");
        if (!manager.isAvailable()) {
            return CompletableFuture.completedFuture(failed("Music center storage is unavailable"));
        }
        if (centerSlot < 0 || centerSlot >= MusicCenterRepository.SLOT_COUNT) {
            return CompletableFuture.completedFuture(rejected(ExchangeStatus.REJECTED_INVALID, "Center slot out of range"));
        }
        if (playerSlot < 0 || playerSlot >= player.getInventory().getSize()) {
            return CompletableFuture.completedFuture(rejected(ExchangeStatus.REJECTED_INVALID, "Player slot out of range"));
        }
        if (!player.isOnline()) {
            return CompletableFuture.completedFuture(rejected(ExchangeStatus.REJECTED_NOT_FOUND, "Player is offline"));
        }
        UUID playerId = player.getUniqueId();
        if (!markBusy(player, playerId)) {
            return CompletableFuture.completedFuture(rejected(ExchangeStatus.REJECTED_INVALID, "Exchange already in progress"));
        }
        ItemStack stack;
        try {
            stack = player.getInventory().getItem(playerSlot);
        } catch (RuntimeException e) {
            releaseBusy(playerId);
            logger.log(Level.SEVERE, "Failed to read deposit item player=" + playerId, e);
            return CompletableFuture.completedFuture(failed("Failed to read player inventory slot"));
        }
        if (!MusicCenterDiscEligibility.isSupportedDisc(stack) || stack.getAmount() != 1) {
            releaseBusy(playerId);
            return CompletableFuture.completedFuture(rejected(ExchangeStatus.REJECTED_INVALID, "Not a single supported disc"));
        }
        byte[] data;
        try {
            data = MusicCenterItemCodec.serialize(stack);
        } catch (RuntimeException e) {
            releaseBusy(playerId);
            logger.log(Level.SEVERE, "Failed to serialize deposit item player=" + playerId, e);
            return CompletableFuture.completedFuture(failed("Failed to snapshot item"));
        }
        Location location;
        try {
            location = player.getLocation().clone();
        } catch (RuntimeException e) {
            releaseBusy(playerId);
            logger.log(Level.SEVERE, "Failed to read deposit player location player=" + playerId, e);
            return CompletableFuture.completedFuture(failed("Failed to read player location"));
        }
        CompletableFuture<ExchangeResult> future = new CompletableFuture<>();
        manager.submitDatabaseTask("prepare player deposit player=" + playerId,
                        () -> exchange.prepareDeposit(centerId, playerId, centerSlot, data))
                .whenComplete((prepared, error) -> {
                    boolean scheduled = manager.scheduleOnGameThread(location, "handle player deposit preparation",
                            () -> safeRun(playerId, future, "handle player deposit preparation", () ->
                                    handleDepositPrepared(playerId, playerSlot, centerId, location, future,
                                            data, prepared, error, expectedMenu)));
                    if (!scheduled) {
                        handleDepositScheduleRejected(playerId, location, future, prepared, error);
                    }
                });
        return future;
    }

    /**
     * Moves a disc from a center slot into the first free player inventory slot.
     *
     * @apiNote Call from the game thread that owns the player. The returned future completes on the game thread,
     * except when the region scheduler rejects the completion callback; then it completes with a failure result and
     * releases the player lock immediately.
     */
    public CompletableFuture<ExchangeResult> withdraw(Player player, UUID centerId, int centerSlot) {
        return withdrawInternal(player, centerId, centerSlot, null);
    }

    public CompletableFuture<ExchangeResult> withdraw(Player player, UUID centerId, int centerSlot,
                                                      MusicCenterMenu expectedMenu) {
        return withdrawInternal(player, centerId, centerSlot, expectedMenu);
    }

    private CompletableFuture<ExchangeResult> withdrawInternal(Player player, UUID centerId, int centerSlot,
                                                               MusicCenterMenu expectedMenu) {
        Objects.requireNonNull(player, "player");
        Objects.requireNonNull(centerId, "centerId");
        if (!manager.isAvailable()) {
            return CompletableFuture.completedFuture(failed("Music center storage is unavailable"));
        }
        if (centerSlot < 0 || centerSlot >= MusicCenterRepository.SLOT_COUNT) {
            return CompletableFuture.completedFuture(rejected(ExchangeStatus.REJECTED_INVALID, "Center slot out of range"));
        }
        if (!player.isOnline()) {
            return CompletableFuture.completedFuture(rejected(ExchangeStatus.REJECTED_NOT_FOUND, "Player is offline"));
        }
        int reservedSlot = player.getInventory().firstEmpty();
        if (reservedSlot < 0) {
            return CompletableFuture.completedFuture(rejected(ExchangeStatus.REJECTED_SLOT_OCCUPIED,
                    "Player inventory is full"));
        }
        return beginWithdrawAt(player, centerId, centerSlot, reservedSlot, expectedMenu);
    }

    /**
     * Moves a disc from a center slot into a specific player storage slot. Used by the virtual menu so the item
     * never has to be placed on the player's real cursor.
     */
    public CompletableFuture<ExchangeResult> withdrawToSlot(Player player, UUID centerId, int centerSlot,
                                                             int playerSlot) {
        return withdrawToSlotInternal(player, centerId, centerSlot, playerSlot, null);
    }

    public CompletableFuture<ExchangeResult> withdrawToSlot(Player player, UUID centerId, int centerSlot,
                                                             int playerSlot, MusicCenterMenu expectedMenu) {
        return withdrawToSlotInternal(player, centerId, centerSlot, playerSlot, expectedMenu);
    }

    private CompletableFuture<ExchangeResult> withdrawToSlotInternal(Player player, UUID centerId, int centerSlot,
                                                                      int playerSlot, MusicCenterMenu expectedMenu) {
        Objects.requireNonNull(player, "player");
        Objects.requireNonNull(centerId, "centerId");
        if (!manager.isAvailable()) {
            return CompletableFuture.completedFuture(failed("Music center storage is unavailable"));
        }
        if (centerSlot < 0 || centerSlot >= MusicCenterRepository.SLOT_COUNT) {
            return CompletableFuture.completedFuture(rejected(ExchangeStatus.REJECTED_INVALID, "Center slot out of range"));
        }
        if (playerSlot < 0 || playerSlot >= PLAYER_STORAGE_SLOT_COUNT) {
            return CompletableFuture.completedFuture(rejected(ExchangeStatus.REJECTED_INVALID, "Player slot out of range"));
        }
        if (!player.isOnline()) {
            return CompletableFuture.completedFuture(rejected(ExchangeStatus.REJECTED_NOT_FOUND, "Player is offline"));
        }
        ItemStack target = player.getInventory().getItem(playerSlot);
        if (target != null && !target.getType().isAir()) {
            return CompletableFuture.completedFuture(rejected(ExchangeStatus.REJECTED_SLOT_OCCUPIED,
                    "Target player inventory slot is occupied"));
        }
        return beginWithdrawAt(player, centerId, centerSlot, playerSlot, expectedMenu);
    }

    /**
     * Deposits the single supported disc on the player's cursor into a center slot. The journal is prepared before
     * the cursor is cleared and the player inventory data is saved before SQLite confirmation.
     */
    public CompletableFuture<ExchangeResult> depositFromCursor(Player player, UUID centerId, int centerSlot) {
        return depositFromCursorInternal(player, centerId, centerSlot, null);
    }

    public CompletableFuture<ExchangeResult> depositFromCursor(Player player, UUID centerId, int centerSlot,
                                                               MusicCenterMenu expectedMenu) {
        return depositFromCursorInternal(player, centerId, centerSlot, expectedMenu);
    }

    private CompletableFuture<ExchangeResult> depositFromCursorInternal(Player player, UUID centerId,
                                                                        int centerSlot,
                                                                        MusicCenterMenu expectedMenu) {
        Objects.requireNonNull(player, "player");
        Objects.requireNonNull(centerId, "centerId");
        if (!manager.isAvailable()) {
            return CompletableFuture.completedFuture(failed("Music center storage is unavailable"));
        }
        if (centerSlot < 0 || centerSlot >= MusicCenterRepository.SLOT_COUNT) {
            return CompletableFuture.completedFuture(rejected(ExchangeStatus.REJECTED_INVALID,
                    "Center slot out of range"));
        }
        if (!player.isOnline()) {
            return CompletableFuture.completedFuture(rejected(ExchangeStatus.REJECTED_NOT_FOUND,
                    "Player is offline"));
        }
        UUID playerId = player.getUniqueId();
        if (!markBusy(player, playerId)) {
            return CompletableFuture.completedFuture(rejected(ExchangeStatus.REJECTED_INVALID,
                    "Exchange already in progress"));
        }
        ItemStack cursor;
        try {
            cursor = player.getItemOnCursor();
        } catch (RuntimeException e) {
            releaseBusy(playerId);
            logger.log(Level.SEVERE, "Failed to read cursor item player=" + playerId, e);
            return CompletableFuture.completedFuture(failed("Failed to read cursor item"));
        }
        if (!MusicCenterDiscEligibility.isSupportedDisc(cursor) || cursor.getAmount() != 1) {
            releaseBusy(playerId);
            return CompletableFuture.completedFuture(rejected(ExchangeStatus.REJECTED_INVALID,
                    "Not a single supported disc on cursor"));
        }
        byte[] data;
        try {
            data = MusicCenterItemCodec.serialize(cursor);
        } catch (RuntimeException e) {
            releaseBusy(playerId);
            logger.log(Level.SEVERE, "Failed to serialize cursor item player=" + playerId, e);
            return CompletableFuture.completedFuture(failed("Failed to snapshot item"));
        }
        Location location;
        try {
            location = player.getLocation().clone();
        } catch (RuntimeException e) {
            releaseBusy(playerId);
            logger.log(Level.SEVERE, "Failed to read cursor deposit location player=" + playerId, e);
            return CompletableFuture.completedFuture(failed("Failed to read player location"));
        }
        CompletableFuture<ExchangeResult> future = new CompletableFuture<>();
        manager.submitDatabaseTask("prepare cursor deposit player=" + playerId,
                        () -> exchange.prepareDeposit(centerId, playerId, centerSlot, data))
                .whenComplete((prepared, error) -> {
                    boolean scheduled = manager.scheduleOnGameThread(location,
                            "handle cursor deposit preparation",
                            () -> safeRun(playerId, future, "handle cursor deposit preparation", () ->
                                    handleCursorDepositPrepared(playerId, centerId, location, future, data,
                                            prepared, error, expectedMenu)));
                    if (!scheduled) {
                        if (prepared != null && prepared.isSuccess()) {
                            JournalEntry operation = prepared.operation();
                            manager.submitDatabaseTask("abort cursor deposit after scheduler failure journal="
                                            + operation.id(),
                                    () -> exchange.abortPreparedDeposit(operation.id(),
                                            "Region scheduler rejected deposit handling"))
                                    .whenComplete((ignored, abortError) ->
                                            finish(playerId, future,
                                                    failed("Scheduler rejected cursor deposit handling")));
                        } else {
                            finish(playerId, future, error != null || prepared == null
                                    ? failed("Cursor deposit preparation failed: "
                                    + (error == null ? "scheduler rejected handling" : error.getMessage()))
                                    : prepared);
                        }
                    }
                });
        return future;
    }

    /**
     * Withdraws a center disc into an occupied player inventory slot, moving the replaced item onto the cursor.
     * The cursor must already be empty.
     */
    public CompletableFuture<ExchangeResult> withdrawToSlotReplacing(Player player, UUID centerId, int centerSlot,
                                                                     int playerSlot) {
        return withdrawToSlotReplacingInternal(player, centerId, centerSlot, playerSlot, null);
    }

    public CompletableFuture<ExchangeResult> withdrawToSlotReplacing(Player player, UUID centerId, int centerSlot,
                                                                     int playerSlot, MusicCenterMenu expectedMenu) {
        return withdrawToSlotReplacingInternal(player, centerId, centerSlot, playerSlot, expectedMenu);
    }

    private CompletableFuture<ExchangeResult> withdrawToSlotReplacingInternal(Player player, UUID centerId,
                                                                              int centerSlot, int playerSlot,
                                                                              MusicCenterMenu expectedMenu) {
        Objects.requireNonNull(player, "player");
        Objects.requireNonNull(centerId, "centerId");
        if (!manager.isAvailable()) {
            return CompletableFuture.completedFuture(failed("Music center storage is unavailable"));
        }
        if (centerSlot < 0 || centerSlot >= MusicCenterRepository.SLOT_COUNT) {
            return CompletableFuture.completedFuture(rejected(ExchangeStatus.REJECTED_INVALID,
                    "Center slot out of range"));
        }
        if (playerSlot < 0 || playerSlot >= PLAYER_STORAGE_SLOT_COUNT) {
            return CompletableFuture.completedFuture(rejected(ExchangeStatus.REJECTED_INVALID,
                    "Player slot out of range"));
        }
        if (!player.isOnline()) {
            return CompletableFuture.completedFuture(rejected(ExchangeStatus.REJECTED_NOT_FOUND,
                    "Player is offline"));
        }
        ItemStack replaced;
        byte[] replacedData;
        try {
            replaced = player.getInventory().getItem(playerSlot);
            if (replaced == null || replaced.getType().isAir()) {
                return CompletableFuture.completedFuture(rejected(ExchangeStatus.REJECTED_SLOT_OCCUPIED,
                        "Target player slot is empty"));
            }
            replacedData = MusicCenterItemCodec.serialize(replaced);
        } catch (RuntimeException e) {
            logger.log(Level.SEVERE, "Failed to snapshot replaced slot player=" + player.getUniqueId(), e);
            return CompletableFuture.completedFuture(failed("Failed to snapshot replaced item"));
        }
        UUID playerId = player.getUniqueId();
        if (!markBusy(player, playerId)) {
            return CompletableFuture.completedFuture(rejected(ExchangeStatus.REJECTED_INVALID,
                    "Exchange already in progress"));
        }
        Location location;
        try {
            location = player.getLocation().clone();
        } catch (RuntimeException e) {
            releaseBusy(playerId);
            logger.log(Level.SEVERE, "Failed to read replacement withdrawal location player=" + playerId, e);
            return CompletableFuture.completedFuture(failed("Failed to read player location"));
        }
        byte[] finalReplacedData = replacedData;
        CompletableFuture<ExchangeResult> future = new CompletableFuture<>();
        manager.submitDatabaseTask("begin replacement withdrawal player=" + playerId,
                        () -> exchange.beginWithdraw(centerId, playerId, centerSlot))
                .whenComplete((begun, error) -> {
                    boolean scheduled = manager.scheduleOnGameThread(location,
                            "handle replacement withdrawal start",
                            () -> safeRun(playerId, future, "handle replacement withdrawal start", () ->
                                    handleWithdrawReplacingStarted(playerId, playerSlot, finalReplacedData, location,
                                            future, begun, error, expectedMenu)));
                    if (!scheduled) {
                        if (begun != null && begun.isSuccess()) {
                            rollbackWithdrawAndFinish(playerId, location, future, begun.operation(),
                                    failed("Scheduler rejected withdrawal handling"));
                        } else {
                            finish(playerId, future, error != null || begun == null
                                    ? failed("Withdrawal start failed: "
                                    + (error == null ? "scheduler rejected handling" : error.getMessage()))
                                    : begun);
                        }
                    }
                });
        return future;
    }

    /**
     * Swaps a single supported disc from a player hotbar slot with a center library disc in one journaled
     * exchange.
     */
    public CompletableFuture<ExchangeResult> exchangeHotbarWithCenter(Player player, UUID centerId, int centerSlot,
                                                                      int hotbarSlot, UUID expectedCenterDiscId) {
        return exchangeHotbarWithCenterInternal(player, centerId, centerSlot, hotbarSlot,
                expectedCenterDiscId, null);
    }

    public CompletableFuture<ExchangeResult> exchangeHotbarWithCenter(Player player, UUID centerId, int centerSlot,
                                                                      int hotbarSlot, UUID expectedCenterDiscId,
                                                                      MusicCenterMenu expectedMenu) {
        return exchangeHotbarWithCenterInternal(player, centerId, centerSlot, hotbarSlot,
                expectedCenterDiscId, expectedMenu);
    }

    private CompletableFuture<ExchangeResult> exchangeHotbarWithCenterInternal(Player player, UUID centerId,
                                                                                int centerSlot, int hotbarSlot,
                                                                                UUID expectedCenterDiscId,
                                                                                MusicCenterMenu expectedMenu) {
        Objects.requireNonNull(player, "player");
        Objects.requireNonNull(centerId, "centerId");
        Objects.requireNonNull(expectedCenterDiscId, "expectedCenterDiscId");
        if (!manager.isAvailable()) {
            return CompletableFuture.completedFuture(failed("Music center storage is unavailable"));
        }
        if (centerSlot < 0 || centerSlot >= MusicCenterRepository.SLOT_COUNT) {
            return CompletableFuture.completedFuture(rejected(ExchangeStatus.REJECTED_INVALID,
                    "Center slot out of range"));
        }
        if (hotbarSlot < 0 || hotbarSlot >= PLAYER_HOTBAR_SLOT_COUNT) {
            return CompletableFuture.completedFuture(rejected(ExchangeStatus.REJECTED_INVALID,
                    "Hotbar slot out of range"));
        }
        if (!player.isOnline()) {
            return CompletableFuture.completedFuture(rejected(ExchangeStatus.REJECTED_NOT_FOUND,
                    "Player is offline"));
        }
        ItemStack hotbarStack;
        byte[] hotbarData;
        try {
            hotbarStack = player.getInventory().getItem(hotbarSlot);
            if (!MusicCenterDiscEligibility.isSupportedDisc(hotbarStack) || hotbarStack.getAmount() != 1) {
                return CompletableFuture.completedFuture(rejected(ExchangeStatus.REJECTED_INVALID,
                        "Not a single supported disc in hotbar slot"));
            }
            hotbarData = MusicCenterItemCodec.serialize(hotbarStack);
        } catch (RuntimeException e) {
            logger.log(Level.SEVERE, "Failed to snapshot hotbar exchange item player=" + player.getUniqueId(), e);
            return CompletableFuture.completedFuture(failed("Failed to snapshot hotbar item"));
        }
        UUID playerId = player.getUniqueId();
        if (!markBusy(player, playerId)) {
            return CompletableFuture.completedFuture(rejected(ExchangeStatus.REJECTED_INVALID,
                    "Exchange already in progress"));
        }
        Location location;
        try {
            location = player.getLocation().clone();
        } catch (RuntimeException e) {
            releaseBusy(playerId);
            logger.log(Level.SEVERE, "Failed to read hotbar exchange location player=" + playerId, e);
            return CompletableFuture.completedFuture(failed("Failed to read player location"));
        }
        byte[] finalHotbarData = hotbarData;
        CompletableFuture<ExchangeResult> future = new CompletableFuture<>();
        manager.submitDatabaseTask("prepare hotbar exchange player=" + playerId,
                        () -> exchange.prepareExchange(centerId, playerId, centerSlot, finalHotbarData,
                                expectedCenterDiscId))
                .whenComplete((prepared, error) -> {
                    boolean scheduled = manager.scheduleOnGameThread(location,
                            "handle hotbar exchange preparation",
                            () -> safeRun(playerId, future, "handle hotbar exchange preparation", () ->
                                    handleHotbarExchangePrepared(playerId, centerId, hotbarSlot, finalHotbarData,
                                            expectedCenterDiscId, location, future, prepared, error,
                                            expectedMenu)));
                    if (!scheduled) {
                        if (prepared != null && prepared.isSuccess()) {
                            JournalEntry operation = prepared.operation();
                            manager.submitDatabaseTask("rollback hotbar exchange journal=" + operation.id(),
                                            () -> exchange.rollbackExchange(operation.id(), expectedCenterDiscId,
                                                    "Region scheduler rejected exchange handling"))
                                    .whenComplete((ignored, rollbackError) ->
                                            finish(playerId, future,
                                                    failed("Scheduler rejected hotbar exchange handling")));
                        } else {
                            finish(playerId, future, error != null || prepared == null
                                    ? failed("Hotbar exchange preparation failed: "
                                    + (error == null ? "scheduler rejected handling" : error.getMessage()))
                                    : prepared);
                        }
                    }
                });
        return future;
    }

    /**
     * Commits a pending replacement move where the held center disc leaves the cursor for a free center slot.
     */
    public CompletableFuture<ExchangeResult> movePendingSwap(Player player, UUID centerId, int sourceSlot,
                                                            int targetSlot, UUID pendingJournalId,
                                                            UUID expectedDiscId) {
        return movePendingSwapInternal(player, centerId, sourceSlot, targetSlot, pendingJournalId,
                expectedDiscId, null);
    }

    public CompletableFuture<ExchangeResult> movePendingSwap(Player player, UUID centerId, int sourceSlot,
                                                            int targetSlot, UUID pendingJournalId,
                                                            UUID expectedDiscId, MusicCenterMenu expectedMenu) {
        return movePendingSwapInternal(player, centerId, sourceSlot, targetSlot, pendingJournalId,
                expectedDiscId, expectedMenu);
    }

    private CompletableFuture<ExchangeResult> movePendingSwapInternal(Player player, UUID centerId, int sourceSlot,
                                                                      int targetSlot, UUID pendingJournalId,
                                                                      UUID expectedDiscId,
                                                                      MusicCenterMenu expectedMenu) {
        Objects.requireNonNull(player, "player");
        Objects.requireNonNull(centerId, "centerId");
        Objects.requireNonNull(pendingJournalId, "pendingJournalId");
        Objects.requireNonNull(expectedDiscId, "expectedDiscId");
        if (!manager.isAvailable()) {
            return CompletableFuture.completedFuture(failed("Music center storage is unavailable"));
        }
        if (sourceSlot < 0 || sourceSlot >= MusicCenterRepository.SLOT_COUNT
                || targetSlot < 0 || targetSlot >= MusicCenterRepository.SLOT_COUNT) {
            return CompletableFuture.completedFuture(rejected(ExchangeStatus.REJECTED_INVALID,
                    "Center slot out of range"));
        }
        if (!player.isOnline()) {
            return CompletableFuture.completedFuture(rejected(ExchangeStatus.REJECTED_NOT_FOUND,
                    "Player is offline"));
        }
        if (expectedMenu != null && (!isExpectedMenuValid(player, expectedMenu)
                || !expectedMenu.isCursorManaged()
                || expectedMenu.heldDisc() == null
                || expectedMenu.heldDisc().slot() != sourceSlot
                || !expectedMenu.heldDisc().discId().equals(expectedDiscId)
                || expectedMenu.pendingInsert() == null
                || !expectedMenu.pendingInsert().journalId().equals(pendingJournalId)
                || !matchesAny(player.getItemOnCursor(), expectedMenu.heldDisc().itemData()))) {
            return CompletableFuture.completedFuture(rejected(ExchangeStatus.REJECTED_INVALID,
                    "Music center session or cursor changed before pending move"));
        }
        UUID playerId = player.getUniqueId();
        if (!markBusy(player, playerId)) {
            return CompletableFuture.completedFuture(rejected(ExchangeStatus.REJECTED_INVALID,
                    "Exchange already in progress"));
        }
        Location location;
        try {
            location = player.getLocation().clone();
        } catch (RuntimeException e) {
            releaseBusy(playerId);
            logger.log(Level.SEVERE, "Failed to read pending move location player=" + playerId, e);
            return CompletableFuture.completedFuture(failed("Failed to read player location"));
        }
        CompletableFuture<ExchangeResult> future = new CompletableFuture<>();
        manager.submitDatabaseTask("commit pending swap move journal=" + pendingJournalId,
                        () -> exchange.commitReplacementMove(pendingJournalId, expectedDiscId, targetSlot))
                .whenComplete((result, error) -> {
                    ExchangeResult finalResult = error != null || result == null
                            ? failed("Pending swap move failed: "
                            + (error == null ? "no result" : error.getMessage()))
                            : result;
                    if (!manager.scheduleOnGameThread(location, "finish pending swap move",
                            () -> finish(playerId, future, finalResult))) {
                        finish(playerId, future, finalResult);
                    }
                });
        return future;
    }

    /**
     * Extracts the held disc from a pending replacement swap into a player inventory slot, delivering the replaced
     * item to the cursor and committing the pending replacement item into the center.
     */
    public CompletableFuture<ExchangeResult> extractPendingSwapToSlot(Player player, UUID centerId, int sourceSlot,
                                                                      int playerSlot, UUID pendingJournalId,
                                                                      UUID expectedDiscId) {
        return extractPendingSwapToSlotInternal(player, centerId, sourceSlot, playerSlot,
                pendingJournalId, expectedDiscId, null);
    }

    public CompletableFuture<ExchangeResult> extractPendingSwapToSlot(Player player, UUID centerId, int sourceSlot,
                                                                      int playerSlot, UUID pendingJournalId,
                                                                      UUID expectedDiscId,
                                                                      MusicCenterMenu expectedMenu) {
        return extractPendingSwapToSlotInternal(player, centerId, sourceSlot, playerSlot,
                pendingJournalId, expectedDiscId, expectedMenu);
    }

    private CompletableFuture<ExchangeResult> extractPendingSwapToSlotInternal(Player player, UUID centerId,
                                                                                int sourceSlot, int playerSlot,
                                                                                UUID pendingJournalId,
                                                                                UUID expectedDiscId,
                                                                                MusicCenterMenu expectedMenu) {
        Objects.requireNonNull(player, "player");
        Objects.requireNonNull(centerId, "centerId");
        Objects.requireNonNull(pendingJournalId, "pendingJournalId");
        Objects.requireNonNull(expectedDiscId, "expectedDiscId");
        if (!manager.isAvailable()) {
            return CompletableFuture.completedFuture(failed("Music center storage is unavailable"));
        }
        if (sourceSlot < 0 || sourceSlot >= MusicCenterRepository.SLOT_COUNT
                || playerSlot < 0 || playerSlot >= PLAYER_STORAGE_SLOT_COUNT) {
            return CompletableFuture.completedFuture(rejected(ExchangeStatus.REJECTED_INVALID,
                    "Slot out of range"));
        }
        if (!player.isOnline()) {
            return CompletableFuture.completedFuture(rejected(ExchangeStatus.REJECTED_NOT_FOUND,
                    "Player is offline"));
        }
        byte[] replacedData;
        try {
            ItemStack replaced = player.getInventory().getItem(playerSlot);
            replacedData = replaced == null || replaced.getType().isAir()
                    ? null : MusicCenterItemCodec.serialize(replaced);
        } catch (RuntimeException e) {
            logger.log(Level.SEVERE, "Failed to snapshot pending extraction slot player=" + player.getUniqueId(), e);
            return CompletableFuture.completedFuture(failed("Failed to snapshot player slot"));
        }
        UUID playerId = player.getUniqueId();
        if (!markBusy(player, playerId)) {
            return CompletableFuture.completedFuture(rejected(ExchangeStatus.REJECTED_INVALID,
                    "Exchange already in progress"));
        }
        Location location;
        try {
            location = player.getLocation().clone();
        } catch (RuntimeException e) {
            releaseBusy(playerId);
            logger.log(Level.SEVERE, "Failed to read pending extraction location player=" + playerId, e);
            return CompletableFuture.completedFuture(failed("Failed to read player location"));
        }
        byte[] finalReplacedData = replacedData;
        CompletableFuture<ExchangeResult> future = new CompletableFuture<>();
        manager.submitDatabaseTask("begin pending replacement extraction journal=" + pendingJournalId,
                        () -> exchange.beginReplacementWithdraw(pendingJournalId, playerId, expectedDiscId))
                .whenComplete((begun, error) -> {
                    boolean scheduled = manager.scheduleOnGameThread(location,
                            "handle pending replacement extraction",
                            () -> safeRun(playerId, future, "handle pending replacement extraction", () ->
                                    handlePendingExtractionStarted(playerId, centerId, sourceSlot, playerSlot,
                                            finalReplacedData, pendingJournalId, expectedDiscId, location, future,
                                            begun, error, expectedMenu)));
                    if (!scheduled) {
                        if (begun != null && begun.isSuccess()) {
                            rollbackReplacementWithdrawAndFinish(playerId, location, future, begun.operation(),
                                    failed("Scheduler rejected replacement withdrawal handling"));
                        } else {
                            finish(playerId, future, error != null || begun == null
                                    ? failed("Replacement withdrawal start failed: "
                                    + (error == null ? "scheduler rejected handling" : error.getMessage()))
                                    : begun);
                        }
                    }
                });
        return future;
    }

    /**
     * Drops the held disc of a pending replacement swap, committing the pending replacement into its old slot.
     */
    public CompletableFuture<ExchangeResult> dropPendingSwap(Player player, UUID centerId, int sourceSlot,
                                                            UUID pendingJournalId, UUID expectedDiscId) {
        return dropPendingSwapInternal(player, centerId, sourceSlot, pendingJournalId,
                expectedDiscId, null);
    }

    public CompletableFuture<ExchangeResult> dropPendingSwap(Player player, UUID centerId, int sourceSlot,
                                                            UUID pendingJournalId, UUID expectedDiscId,
                                                            MusicCenterMenu expectedMenu) {
        return dropPendingSwapInternal(player, centerId, sourceSlot, pendingJournalId,
                expectedDiscId, expectedMenu);
    }

    private CompletableFuture<ExchangeResult> dropPendingSwapInternal(Player player, UUID centerId, int sourceSlot,
                                                                      UUID pendingJournalId, UUID expectedDiscId,
                                                                      MusicCenterMenu expectedMenu) {
        Objects.requireNonNull(player, "player");
        Objects.requireNonNull(centerId, "centerId");
        Objects.requireNonNull(pendingJournalId, "pendingJournalId");
        Objects.requireNonNull(expectedDiscId, "expectedDiscId");
        if (!manager.isAvailable()) {
            return CompletableFuture.completedFuture(failed("Music center storage is unavailable"));
        }
        if (sourceSlot < 0 || sourceSlot >= MusicCenterRepository.SLOT_COUNT) {
            return CompletableFuture.completedFuture(rejected(ExchangeStatus.REJECTED_INVALID,
                    "Center slot out of range"));
        }
        if (!player.isOnline()) {
            return CompletableFuture.completedFuture(rejected(ExchangeStatus.REJECTED_NOT_FOUND,
                    "Player is offline"));
        }
        UUID playerId = player.getUniqueId();
        if (!markBusy(player, playerId)) {
            return CompletableFuture.completedFuture(rejected(ExchangeStatus.REJECTED_INVALID,
                    "Exchange already in progress"));
        }
        Location location;
        try {
            location = player.getLocation().clone();
        } catch (RuntimeException e) {
            releaseBusy(playerId);
            logger.log(Level.SEVERE, "Failed to read pending drop location player=" + playerId, e);
            return CompletableFuture.completedFuture(failed("Failed to read player location"));
        }
        CompletableFuture<ExchangeResult> future = new CompletableFuture<>();
        manager.submitDatabaseTask("begin pending swap drop journal=" + pendingJournalId,
                        () -> exchange.beginReplacementWithdraw(pendingJournalId, playerId, expectedDiscId))
                .whenComplete((begun, error) -> {
                    boolean scheduled = manager.scheduleOnGameThread(location, "handle pending swap drop",
                            () -> safeRun(playerId, future, "handle pending swap drop", () ->
                                    handlePendingDropStarted(playerId, centerId, pendingJournalId, location, future,
                                            begun, error, expectedDiscId, expectedMenu)));
                    if (!scheduled) {
                        if (begun != null && begun.isSuccess()) {
                            rollbackReplacementWithdrawAndFinish(playerId, location, future, begun.operation(),
                                    failed("Scheduler rejected pending drop handling"));
                        } else {
                            finish(playerId, future, error != null || begun == null
                                    ? failed("Pending drop start failed: "
                                    + (error == null ? "scheduler rejected handling" : error.getMessage()))
                                    : begun);
                        }
                    }
                });
        return future;
    }

    /**
     * Drops a center disc on the ground. A cancelled or failed item spawn rolls the prepared withdrawal back.
     */
    public CompletableFuture<ExchangeResult> dropCenterDisc(Player player, UUID centerId, int centerSlot) {
        return dropCenterDiscInternal(player, centerId, centerSlot, null);
    }

    public CompletableFuture<ExchangeResult> dropCenterDisc(Player player, UUID centerId, int centerSlot,
                                                            MusicCenterMenu expectedMenu) {
        return dropCenterDiscInternal(player, centerId, centerSlot, expectedMenu);
    }

    private CompletableFuture<ExchangeResult> dropCenterDiscInternal(Player player, UUID centerId, int centerSlot,
                                                                     MusicCenterMenu expectedMenu) {
        Objects.requireNonNull(player, "player");
        Objects.requireNonNull(centerId, "centerId");
        if (!manager.isAvailable()) {
            return CompletableFuture.completedFuture(failed("Music center storage is unavailable"));
        }
        if (centerSlot < 0 || centerSlot >= MusicCenterRepository.SLOT_COUNT) {
            return CompletableFuture.completedFuture(rejected(ExchangeStatus.REJECTED_INVALID,
                    "Center slot out of range"));
        }
        if (!player.isOnline()) {
            return CompletableFuture.completedFuture(rejected(ExchangeStatus.REJECTED_NOT_FOUND,
                    "Player is offline"));
        }
        UUID playerId = player.getUniqueId();
        if (!markBusy(player, playerId)) {
            return CompletableFuture.completedFuture(rejected(ExchangeStatus.REJECTED_INVALID,
                    "Exchange already in progress"));
        }
        Location location;
        try {
            location = player.getLocation().clone();
        } catch (RuntimeException e) {
            releaseBusy(playerId);
            logger.log(Level.SEVERE, "Failed to read drop location player=" + playerId, e);
            return CompletableFuture.completedFuture(failed("Failed to read player location"));
        }
        CompletableFuture<ExchangeResult> future = new CompletableFuture<>();
        manager.submitDatabaseTask("begin center disc drop player=" + playerId,
                        () -> exchange.beginWithdraw(centerId, playerId, centerSlot))
                .whenComplete((begun, error) -> {
                    boolean scheduled = manager.scheduleOnGameThread(location, "handle center disc drop",
                            () -> safeRun(playerId, future, "handle center disc drop", () ->
                                    handleCenterDropStarted(playerId, location, future, begun, error,
                                            expectedMenu)));
                    if (!scheduled) {
                        if (begun != null && begun.isSuccess()) {
                            rollbackWithdrawAndFinish(playerId, location, future, begun.operation(),
                                    failed("Scheduler rejected center drop handling"));
                        } else {
                            finish(playerId, future, error != null || begun == null
                                    ? failed("Center drop start failed: "
                                    + (error == null ? "scheduler rejected handling" : error.getMessage()))
                                    : begun);
                        }
                    }
                });
        return future;
    }

    private void handleCursorDepositPrepared(UUID playerId, UUID centerId, Location location,
                                             CompletableFuture<ExchangeResult> future, byte[] data,
                                             ExchangeResult prepared, Throwable error,
                                             MusicCenterMenu expectedMenu) {
        if (error != null || prepared == null) {
            finish(playerId, future, failed("Cursor deposit preparation failed: "
                    + (error == null ? "no result" : error.getMessage())));
            return;
        }
        if (!prepared.isSuccess()) {
            finish(playerId, future, prepared);
            return;
        }
        JournalEntry operation = prepared.operation();
        Player player = playerLookup.apply(playerId);
        if (player == null || !player.isOnline() || !isOriginalPlayer(playerId, player)) {
            disputeAndFinish(playerId, location, future, operation.id(),
                    "Cursor deposit interrupted before player mutation");
            return;
        }
        if (!manager.isCenterInstanceIntact(centerId) || !isExpectedMenuValid(player, expectedMenu)
                || (expectedMenu != null && expectedMenu.isCursorManaged())) {
            resolveRejectedCursorDeposit(playerId, location, future, operation, data,
                    rejected(ExchangeStatus.REJECTED_CENTER_NOT_READY,
                            "Music center session or instance is no longer available"), expectedMenu);
            return;
        }
        if (!matches(player.getItemOnCursor(), data)) {
            resolveRejectedCursorDeposit(playerId, location, future, operation, data,
                    rejected(ExchangeStatus.REJECTED_INVALID, "Cursor changed before deposit"), expectedMenu);
            return;
        }
        try {
            player.setItemOnCursor(null);
        } catch (RuntimeException e) {
            logger.log(Level.SEVERE, "Failed to clear cursor item player=" + playerId
                    + " journal=" + operation.id(), e);
            resolveRejectedCursorDeposit(playerId, location, future, operation, data,
                    rejected(ExchangeStatus.REJECTED_INVALID, "Failed to clear cursor item"), expectedMenu);
            return;
        }
        ItemStack afterCursor;
        try {
            afterCursor = player.getItemOnCursor();
        } catch (RuntimeException e) {
            logger.log(Level.SEVERE, "Failed to verify cleared cursor player=" + playerId
                    + " journal=" + operation.id(), e);
            restoreCursor(player, data);
            disputeAndFinish(playerId, location, future, operation.id(), "Failed to verify cleared cursor");
            return;
        }
        if (afterCursor != null && !afterCursor.getType().isAir()) {
            restoreCursor(player, data);
            resolveRejectedCursorDeposit(playerId, location, future, operation, data,
                    rejected(ExchangeStatus.REJECTED_INVALID, "Cursor item was not cleared"), expectedMenu);
            return;
        }
        try {
            player.saveData();
        } catch (RuntimeException e) {
            logger.log(Level.SEVERE, "Failed to save player data during cursor deposit player=" + playerId
                    + " journal=" + operation.id(), e);
            restoreCursor(player, data);
            disputeAndFinish(playerId, location, future, operation.id(), "Player data save failed");
            return;
        }
        manager.submitDatabaseTask("commit cursor deposit journal=" + operation.id(),
                        () -> exchange.commitDeposit(operation.id()))
                .whenComplete((result, commitError) -> {
                    ExchangeResult finalResult = ensurePostMutationCommitOutcome(operation.id(), result,
                            commitError, "Deposit confirmation failed");
                    if (!manager.scheduleOnGameThread(location, "finish cursor deposit",
                            () -> finish(playerId, future, finalResult))) {
                        finish(playerId, future, finalResult);
                    }
                });
    }

    private void handleWithdrawReplacingStarted(UUID playerId, int playerSlot, byte[] replacedData,
                                                Location location, CompletableFuture<ExchangeResult> future,
                                                ExchangeResult begun, Throwable error,
                                                MusicCenterMenu expectedMenu) {
        if (error != null || begun == null) {
            finish(playerId, future, failed("Withdrawal start failed: "
                    + (error == null ? "no result" : error.getMessage())));
            return;
        }
        if (!begun.isSuccess()) {
            finish(playerId, future, begun);
            return;
        }
        JournalEntry operation = begun.operation();
        Player player = playerLookup.apply(playerId);
        if (player == null || !player.isOnline() || !isOriginalPlayer(playerId, player)) {
            rollbackWithdrawAndFinish(playerId, location, future, operation,
                    rejected(ExchangeStatus.REJECTED_NOT_FOUND, "Player left before withdrawal"));
            return;
        }
        if (!manager.isCenterInstanceIntact(operation.centerId())
                || !isExpectedMenuValid(player, expectedMenu)
                || (expectedMenu != null && (!isEmptyCursor(player) || expectedMenu.isCursorManaged()))) {
            rollbackWithdrawAndFinish(playerId, location, future, operation,
                    rejected(ExchangeStatus.REJECTED_CENTER_NOT_READY,
                            "Music center session or cursor changed before replacement withdrawal"));
            return;
        }
        if (operation.items().size() != 1) {
            disputeAndFinish(playerId, location, future, operation.id(), "Withdrawal journal has invalid items");
            return;
        }
        byte[] discData = operation.items().getFirst().itemData();
        ItemStack disc;
        ItemStack replaced;
        try {
            disc = MusicCenterItemCodec.deserialize(discData);
            replaced = MusicCenterItemCodec.deserialize(replacedData);
        } catch (RuntimeException e) {
            logger.log(Level.SEVERE, "Failed to deserialize replacement withdrawal journal="
                    + operation.id(), e);
            rollbackWithdrawAndFinish(playerId, location, future, operation,
                    rejected(ExchangeStatus.REJECTED_INVALID, "Failed to restore item snapshot"));
            return;
        }
        ItemStack currentTarget;
        try {
            currentTarget = player.getInventory().getItem(playerSlot);
        } catch (RuntimeException e) {
            logger.log(Level.SEVERE, "Failed to inspect replacement withdrawal slot player=" + playerId
                    + " journal=" + operation.id(), e);
            rollbackWithdrawAndFinish(playerId, location, future, operation,
                    rejected(ExchangeStatus.REJECTED_INVALID, "Failed to inspect player inventory"));
            return;
        }
        if (!matchesAny(currentTarget, replacedData)) {
            rollbackWithdrawAndFinish(playerId, location, future, operation,
                    rejected(ExchangeStatus.REJECTED_SLOT_OCCUPIED, "Player slot changed before withdrawal"));
            return;
        }
        try {
            player.getInventory().setItem(playerSlot, disc);
            player.setItemOnCursor(replaced);
        } catch (RuntimeException e) {
            logger.log(Level.SEVERE, "Failed to swap replacement withdrawal player=" + playerId
                    + " journal=" + operation.id(), e);
            boolean restored = restoreSlotAny(player, playerSlot, replacedData);
            try {
                player.setItemOnCursor(null);
            } catch (RuntimeException ignored) {
                restored = false;
            }
            if (restored) {
                rollbackWithdrawAndFinish(playerId, location, future, operation,
                        rejected(ExchangeStatus.REJECTED_INVALID, "Failed to apply withdrawal swap"));
            } else {
                consumeMaterializedCursor(expectedMenu);
                disputeAndFinish(playerId, location, future, operation.id(),
                        "Unknown inventory state after failed withdrawal swap");
            }
            return;
        }
        try {
            player.saveData();
        } catch (RuntimeException e) {
            logger.log(Level.SEVERE, "Failed to save player data during replacement withdrawal player="
                    + playerId + " journal=" + operation.id(), e);
            boolean restoredSlot = restoreSlotAny(player, playerSlot, replacedData);
            boolean clearedCursor = clearCursor(player);
            if (restoredSlot && clearedCursor) {
                rollbackWithdrawAndFinish(playerId, location, future, operation,
                        rejected(ExchangeStatus.REJECTED_INVALID, "Player data save failed"));
            } else {
                consumeMaterializedCursor(expectedMenu);
                disputeAndFinish(playerId, location, future, operation.id(),
                        "Player data save and inventory cleanup failed");
            }
            return;
        }
        consumeMaterializedCursor(expectedMenu);
        manager.submitDatabaseTask("commit replacement withdrawal journal=" + operation.id(),
                        () -> exchange.commitWithdraw(operation.id()))
                .whenComplete((result, commitError) -> {
                    ExchangeResult finalResult = ensurePostMutationCommitOutcome(operation.id(), result,
                            commitError, "Withdrawal confirmation failed");
                    if (!manager.scheduleOnGameThread(location, "finish replacement withdrawal",
                            () -> finish(playerId, future, finalResult))) {
                        finish(playerId, future, finalResult);
                    }
                });
    }

    private void handleHotbarExchangePrepared(UUID playerId, UUID centerId, int hotbarSlot, byte[] hotbarData,
                                              UUID expectedOutgoingId, Location location,
                                              CompletableFuture<ExchangeResult> future,
                                              ExchangeResult prepared, Throwable error,
                                              MusicCenterMenu expectedMenu) {
        if (error != null || prepared == null) {
            finish(playerId, future, failed("Hotbar exchange preparation failed: "
                    + (error == null ? "no result" : error.getMessage())));
            return;
        }
        if (!prepared.isSuccess()) {
            finish(playerId, future, prepared);
            return;
        }
        JournalEntry operation = prepared.operation();
        Player player = playerLookup.apply(playerId);
        if (player == null || !player.isOnline() || !isOriginalPlayer(playerId, player)) {
            rollbackExchangeAndFinish(playerId, location, future, operation, expectedOutgoingId,
                    rejected(ExchangeStatus.REJECTED_NOT_FOUND, "Player left before hotbar exchange"));
            return;
        }
        if (!manager.isCenterInstanceIntact(centerId) || !isExpectedMenuValid(player, expectedMenu)
                || (expectedMenu != null && (expectedMenu.isCursorManaged() || !isEmptyCursor(player)))) {
            rollbackExchangeAndFinish(playerId, location, future, operation, expectedOutgoingId,
                    rejected(ExchangeStatus.REJECTED_CENTER_NOT_READY,
                            "Music center session or cursor changed before hotbar exchange"));
            return;
        }
        JournalItem outgoingItem = null;
        for (JournalItem item : operation.items()) {
            if (item.itemId().equals(expectedOutgoingId)) {
                outgoingItem = item;
                break;
            }
        }
        if (outgoingItem == null) {
            disputeAndFinish(playerId, location, future, operation.id(),
                    "Hotbar exchange journal has no outgoing disc");
            return;
        }
        ItemStack outgoing;
        try {
            outgoing = MusicCenterItemCodec.deserialize(outgoingItem.itemData());
        } catch (RuntimeException e) {
            logger.log(Level.SEVERE, "Failed to deserialize hotbar exchange journal=" + operation.id(), e);
            rollbackExchangeAndFinish(playerId, location, future, operation, expectedOutgoingId,
                    rejected(ExchangeStatus.REJECTED_INVALID, "Failed to restore exchange snapshot"));
            return;
        }
        ItemStack current;
        try {
            current = player.getInventory().getItem(hotbarSlot);
        } catch (RuntimeException e) {
            logger.log(Level.SEVERE, "Failed to inspect hotbar slot player=" + playerId
                    + " journal=" + operation.id(), e);
            rollbackExchangeAndFinish(playerId, location, future, operation, expectedOutgoingId,
                    rejected(ExchangeStatus.REJECTED_INVALID, "Failed to inspect player inventory"));
            return;
        }
        if (!matches(current, hotbarData)) {
            rollbackExchangeAndFinish(playerId, location, future, operation, expectedOutgoingId,
                    rejected(ExchangeStatus.REJECTED_SLOT_OCCUPIED, "Hotbar slot changed before exchange"));
            return;
        }
        try {
            player.getInventory().setItem(hotbarSlot, outgoing);
        } catch (RuntimeException e) {
            logger.log(Level.SEVERE, "Failed to set hotbar exchange item player=" + playerId
                    + " journal=" + operation.id(), e);
            rollbackExchangeAndFinish(playerId, location, future, operation, expectedOutgoingId,
                    rejected(ExchangeStatus.REJECTED_INVALID, "Failed to set hotbar exchange item"));
            return;
        }
        try {
            player.saveData();
        } catch (RuntimeException e) {
            logger.log(Level.SEVERE, "Failed to save player data during hotbar exchange player=" + playerId
                    + " journal=" + operation.id(), e);
            boolean restored = restoreSlot(player, hotbarSlot, hotbarData);
            if (restored) {
                rollbackExchangeAndFinish(playerId, location, future, operation, expectedOutgoingId,
                        rejected(ExchangeStatus.REJECTED_INVALID, "Player data save failed"));
            } else {
                disputeAndFinish(playerId, location, future, operation.id(),
                        "Player data save and inventory cleanup failed");
            }
            return;
        }
        manager.submitDatabaseTask("commit hotbar exchange journal=" + operation.id(),
                        () -> exchange.commitExchange(operation.id(), expectedOutgoingId))
                .whenComplete((result, commitError) -> {
                    ExchangeResult finalResult = ensurePostMutationCommitOutcome(operation.id(), result,
                            commitError, "Hotbar exchange confirmation failed");
                    if (!manager.scheduleOnGameThread(location, "finish hotbar exchange",
                            () -> finish(playerId, future, finalResult))) {
                        finish(playerId, future, finalResult);
                    }
                });
    }

    private void handlePendingExtractionStarted(UUID playerId, UUID centerId, int sourceSlot, int playerSlot,
                                                byte[] replacedData, UUID pendingJournalId, UUID expectedDiscId,
                                                Location location, CompletableFuture<ExchangeResult> future,
                                                ExchangeResult begun, Throwable error,
                                                MusicCenterMenu expectedMenu) {
        if (error != null || begun == null) {
            finish(playerId, future, failed("Replacement withdrawal start failed: "
                    + (error == null ? "no result" : error.getMessage())));
            return;
        }
        if (!begun.isSuccess()) {
            finish(playerId, future, begun);
            return;
        }
        JournalEntry operation = begun.operation();
        Player player = playerLookup.apply(playerId);
        if (player == null || !player.isOnline() || !isOriginalPlayer(playerId, player)) {
            rollbackReplacementWithdrawAndFinish(playerId, location, future, operation,
                    rejected(ExchangeStatus.REJECTED_NOT_FOUND, "Player left before extraction"));
            return;
        }
        if (!manager.isCenterInstanceIntact(centerId) || !isExpectedMenuValid(player, expectedMenu)
                || (expectedMenu != null && (!expectedMenu.isCursorManaged()
                || expectedMenu.heldDisc() == null
                || expectedMenu.heldDisc().slot() != sourceSlot
                || !expectedMenu.heldDisc().discId().equals(expectedDiscId)
                || expectedMenu.pendingInsert() == null
                || !expectedMenu.pendingInsert().journalId().equals(pendingJournalId)
                || !matchesAny(player.getItemOnCursor(), expectedMenu.heldDisc().itemData())))) {
            rollbackReplacementWithdrawAndFinish(playerId, location, future, operation,
                    rejected(ExchangeStatus.REJECTED_CENTER_NOT_READY,
                            "Music center session or cursor changed before pending extraction"));
            return;
        }
        if (operation.items().size() != 1) {
            rollbackReplacementWithdrawAndFinish(playerId, location, future, operation,
                    failed("Replacement withdrawal journal has invalid items"));
            return;
        }
        ItemStack disc;
        try {
            disc = MusicCenterItemCodec.deserialize(operation.items().getFirst().itemData());
        } catch (RuntimeException e) {
            logger.log(Level.SEVERE, "Failed to deserialize pending extraction journal=" + operation.id(), e);
            rollbackReplacementWithdrawAndFinish(playerId, location, future, operation,
                    rejected(ExchangeStatus.REJECTED_INVALID, "Failed to restore item snapshot"));
            return;
        }
        ItemStack currentTarget;
        try {
            currentTarget = player.getInventory().getItem(playerSlot);
        } catch (RuntimeException e) {
            logger.log(Level.SEVERE, "Failed to inspect pending extraction slot player=" + playerId
                    + " journal=" + operation.id(), e);
            rollbackReplacementWithdrawAndFinish(playerId, location, future, operation,
                    rejected(ExchangeStatus.REJECTED_INVALID, "Failed to inspect player inventory"));
            return;
        }
        if (replacedData == null) {
            if (currentTarget != null && !currentTarget.getType().isAir()) {
                rollbackReplacementWithdrawAndFinish(playerId, location, future, operation,
                        rejected(ExchangeStatus.REJECTED_SLOT_OCCUPIED,
                                "Reserved extraction slot was overwritten"));
                return;
            }
        } else if (!matchesAny(currentTarget, replacedData)) {
            rollbackReplacementWithdrawAndFinish(playerId, location, future, operation,
                    rejected(ExchangeStatus.REJECTED_SLOT_OCCUPIED,
                            "Player slot changed before extraction"));
            return;
        }
        ItemStack replaced;
        try {
            replaced = replacedData == null ? null : MusicCenterItemCodec.deserialize(replacedData);
        } catch (RuntimeException e) {
            logger.log(Level.SEVERE, "Failed to deserialize replaced slot journal=" + operation.id(), e);
            rollbackReplacementWithdrawAndFinish(playerId, location, future, operation,
                    rejected(ExchangeStatus.REJECTED_INVALID, "Failed to restore replaced item snapshot"));
            return;
        }
        try {
            player.getInventory().setItem(playerSlot, disc);
            player.setItemOnCursor(replaced);
        } catch (RuntimeException e) {
            logger.log(Level.SEVERE, "Failed to apply pending extraction player=" + playerId
                    + " journal=" + operation.id(), e);
            boolean restored = restoreSlotAny(player, playerSlot, replacedData);
            try {
                player.setItemOnCursor(null);
            } catch (RuntimeException ignored) {
                restored = false;
            }
            if (restored) {
                rollbackReplacementWithdrawAndFinish(playerId, location, future, operation,
                        rejected(ExchangeStatus.REJECTED_INVALID, "Failed to apply pending extraction"));
            } else {
                disputeReplacementPairAndFinish(playerId, location, future, pendingJournalId,
                        operation.id(), "Unknown inventory state after failed pending extraction",
                        expectedMenu);
            }
            return;
        }
        try {
            player.saveData();
        } catch (RuntimeException e) {
            logger.log(Level.SEVERE, "Failed to save player data during pending extraction player=" + playerId
                    + " journal=" + operation.id(), e);
            boolean restoredSlot = restoreSlotAny(player, playerSlot, replacedData);
            boolean clearedCursor = clearCursor(player);
            if (restoredSlot && clearedCursor) {
                rollbackReplacementWithdrawAndFinish(playerId, location, future, operation,
                        rejected(ExchangeStatus.REJECTED_INVALID, "Player data save failed"));
            } else {
                disputeReplacementPairAndFinish(playerId, location, future, pendingJournalId,
                        operation.id(), "Player data save and inventory cleanup failed", expectedMenu);
            }
            return;
        }
        consumeMaterializedCursor(expectedMenu);
        manager.submitDatabaseTask("commit pending extraction pending=" + pendingJournalId
                        + " withdraw=" + operation.id(),
                        () -> exchange.completeReplacementExtraction(pendingJournalId, operation.id()))
                .whenComplete((result, commitError) -> {
                    ExchangeResult finalResult = result;
                    if (commitError != null || finalResult == null || !finalResult.isSuccess()) {
                        String detail = commitError != null ? commitError.getMessage()
                                : finalResult == null ? "no result"
                                : finalResult.status() + " " + finalResult.message();
                        String reason = "Replacement extraction confirmation failed: " + detail;
                        manager.submitDatabaseTask("dispute pending extraction pending=" + pendingJournalId
                                        + " withdraw=" + operation.id(), () -> {
                            exchange.disputeOperation(pendingJournalId, reason);
                            exchange.disputeOperation(operation.id(), reason);
                            return null;
                        });
                        finalResult = new ExchangeResult(ExchangeStatus.DISPUTED,
                                finalResult == null ? null : finalResult.operation(), reason);
                    }
                    ExchangeResult scheduledResult = finalResult;
                    if (!manager.scheduleOnGameThread(location, "finish pending extraction",
                            () -> finish(playerId, future, scheduledResult))) {
                        finish(playerId, future, scheduledResult);
                    }
                });
    }

    private void handlePendingDropStarted(UUID playerId, UUID centerId, UUID pendingJournalId, Location location,
                                          CompletableFuture<ExchangeResult> future, ExchangeResult begun,
                                          Throwable error, UUID expectedDiscId,
                                          MusicCenterMenu expectedMenu) {
        if (error != null || begun == null) {
            finish(playerId, future, failed("Pending drop start failed: "
                    + (error == null ? "no result" : error.getMessage())));
            return;
        }
        if (!begun.isSuccess()) {
            finish(playerId, future, begun);
            return;
        }
        JournalEntry operation = begun.operation();
        Player player = playerLookup.apply(playerId);
        if (player == null || !player.isOnline() || !isOriginalPlayer(playerId, player)) {
            rollbackReplacementWithdrawAndFinish(playerId, location, future, operation,
                    rejected(ExchangeStatus.REJECTED_NOT_FOUND, "Player left before pending drop"));
            return;
        }
        if (!manager.isCenterInstanceIntact(centerId) || !isExpectedMenuValid(player, expectedMenu)
                || (expectedMenu != null && (!expectedMenu.isCursorManaged()
                || expectedMenu.heldDisc() == null
                || expectedMenu.heldDisc().slot() != operation.sourceSlot()
                || !expectedMenu.heldDisc().discId().equals(expectedDiscId)
                || expectedMenu.pendingInsert() == null
                || !expectedMenu.pendingInsert().journalId().equals(pendingJournalId)
                || !matchesAny(player.getItemOnCursor(), expectedMenu.heldDisc().itemData())))) {
            rollbackReplacementWithdrawAndFinish(playerId, location, future, operation,
                    rejected(ExchangeStatus.REJECTED_CENTER_NOT_READY,
                            "Music center session or cursor changed before pending drop"));
            return;
        }
        if (operation.items().size() != 1) {
            rollbackReplacementWithdrawAndFinish(playerId, location, future, operation,
                    failed("Pending drop journal has invalid items"));
            return;
        }
        ItemStack disc;
        try {
            disc = MusicCenterItemCodec.deserialize(operation.items().getFirst().itemData());
        } catch (RuntimeException e) {
            logger.log(Level.SEVERE, "Failed to deserialize pending drop journal=" + operation.id(), e);
            rollbackReplacementWithdrawAndFinish(playerId, location, future, operation,
                    rejected(ExchangeStatus.REJECTED_INVALID, "Failed to restore item snapshot"));
            return;
        }
        if (!spawnDrop(player, disc)) {
            rollbackReplacementWithdrawAndFinish(playerId, location, future, operation,
                    rejected(ExchangeStatus.REJECTED_INVALID, "Failed to drop music center disc"));
            return;
        }
        try {
            player.setItemOnCursor(null);
        } catch (RuntimeException e) {
            logger.log(Level.WARNING, "Failed to clear cursor after pending drop player=" + playerId
                    + " journal=" + operation.id(), e);
        }
        consumeMaterializedCursor(expectedMenu);
        manager.submitDatabaseTask("complete pending drop pending=" + pendingJournalId
                        + " withdraw=" + operation.id(),
                        () -> exchange.completeReplacementExtraction(pendingJournalId, operation.id()))
                .whenComplete((result, commitError) -> {
                    ExchangeResult finalResult = result;
                    if (commitError != null || finalResult == null || !finalResult.isSuccess()) {
                        String detail = commitError != null ? commitError.getMessage()
                                : finalResult == null ? "no result"
                                : finalResult.status() + " " + finalResult.message();
                        String reason = "Pending drop confirmation failed: " + detail;
                        manager.submitDatabaseTask("dispute dropped pending journals pending="
                                + pendingJournalId + " withdraw=" + operation.id(), () -> {
                            exchange.disputeOperation(operation.id(), reason);
                            exchange.disputeOperation(pendingJournalId, reason);
                            return null;
                        });
                        finalResult = new ExchangeResult(ExchangeStatus.DISPUTED,
                                finalResult == null ? null : finalResult.operation(), reason);
                    }
                    ExchangeResult scheduledResult = finalResult;
                    if (!manager.scheduleOnGameThread(location, "finish pending drop",
                            () -> finish(playerId, future, scheduledResult))) {
                        finish(playerId, future, scheduledResult);
                    }
                });
    }

    private void handleCenterDropStarted(UUID playerId, Location location,
                                         CompletableFuture<ExchangeResult> future,
                                         ExchangeResult begun, Throwable error,
                                         MusicCenterMenu expectedMenu) {
        if (error != null || begun == null) {
            finish(playerId, future, failed("Center drop start failed: "
                    + (error == null ? "no result" : error.getMessage())));
            return;
        }
        if (!begun.isSuccess()) {
            finish(playerId, future, begun);
            return;
        }
        JournalEntry operation = begun.operation();
        Player player = playerLookup.apply(playerId);
        if (player == null || !player.isOnline() || !isOriginalPlayer(playerId, player)) {
            rollbackWithdrawAndFinish(playerId, location, future, operation,
                    rejected(ExchangeStatus.REJECTED_NOT_FOUND, "Player left before center drop"));
            return;
        }
        if (!manager.isCenterInstanceIntact(operation.centerId()) || !isExpectedMenuValid(player, expectedMenu)
                || (expectedMenu != null && !isEmptyCursor(player)
                && !(expectedMenu.isCursorManaged() && expectedMenu.heldDisc() != null
                && matchesAny(player.getItemOnCursor(), expectedMenu.heldDisc().itemData())))) {
            rollbackWithdrawAndFinish(playerId, location, future, operation,
                    rejected(ExchangeStatus.REJECTED_CENTER_NOT_READY,
                            "Music center session or cursor changed before center drop"));
            return;
        }
        if (operation.items().size() != 1) {
            rollbackWithdrawAndFinish(playerId, location, future, operation,
                    failed("Center drop journal has invalid items"));
            return;
        }
        ItemStack disc;
        try {
            disc = MusicCenterItemCodec.deserialize(operation.items().getFirst().itemData());
        } catch (RuntimeException e) {
            logger.log(Level.SEVERE, "Failed to deserialize center drop journal=" + operation.id(), e);
            rollbackWithdrawAndFinish(playerId, location, future, operation,
                    rejected(ExchangeStatus.REJECTED_INVALID, "Failed to restore item snapshot"));
            return;
        }
        if (!spawnDrop(player, disc)) {
            rollbackWithdrawAndFinish(playerId, location, future, operation,
                    rejected(ExchangeStatus.REJECTED_INVALID, "Failed to drop music center disc"));
            return;
        }
        manager.submitDatabaseTask("commit center drop journal=" + operation.id(),
                        () -> exchange.commitWithdraw(operation.id()))
                .whenComplete((result, commitError) -> {
                    ExchangeResult finalResult = result;
                    if (commitError != null || finalResult == null || !finalResult.isSuccess()) {
                        String detail = commitError != null ? commitError.getMessage()
                                : finalResult == null ? "no result"
                                : finalResult.status() + " " + finalResult.message();
                        String reason = "Center drop confirmation failed: " + detail;
                        manager.submitDatabaseTask("dispute center drop journal=" + operation.id(),
                                () -> exchange.disputeOperation(operation.id(), reason));
                        finalResult = new ExchangeResult(ExchangeStatus.DISPUTED,
                                finalResult == null ? null : finalResult.operation(), reason);
                    }
                    ExchangeResult scheduledResult = finalResult;
                    if (!manager.scheduleOnGameThread(location, "finish center drop",
                            () -> finish(playerId, future, scheduledResult))) {
                        finish(playerId, future, scheduledResult);
                    }
                });
    }

    private boolean spawnDrop(Player player, ItemStack disc) {
        try {
            Location dropLocation = player.getLocation().clone().add(0.0d, 1.0d, 0.0d);
            Item dropped = player.getWorld().dropItemNaturally(dropLocation, disc);
            return dropped != null && dropped.isValid() && !dropped.isDead();
        } catch (RuntimeException e) {
            logger.log(Level.SEVERE, "Failed to spawn music center drop player=" + player.getUniqueId(), e);
            return false;
        }
    }

    private void rollbackReplacementWithdrawAndFinish(UUID playerId, Location location,
                                                      CompletableFuture<ExchangeResult> future,
                                                      JournalEntry operation, ExchangeResult outcome) {
        manager.submitDatabaseTask("rollback replacement withdrawal journal=" + operation.id(),
                        () -> exchange.rollbackReplacementWithdraw(operation.id(), outcome.message()))
                .whenComplete((result, error) -> {
                    ExchangeResult finalResult = error != null || result == null
                            ? new ExchangeResult(ExchangeStatus.FAILED, null, outcome.message())
                            : result.isSuccess() ? outcome : result;
                    if (!manager.scheduleOnGameThread(location,
                            "finish rolled back replacement withdrawal",
                            () -> finish(playerId, future, finalResult))) {
                        finish(playerId, future, finalResult);
                    }
                });
    }

    private void rollbackExchangeAndFinish(UUID playerId, Location location,
                                           CompletableFuture<ExchangeResult> future, JournalEntry operation,
                                           UUID outgoingId, ExchangeResult outcome) {
        manager.submitDatabaseTask("rollback exchange journal=" + operation.id(),
                        () -> exchange.rollbackExchange(operation.id(), outgoingId, outcome.message()))
                .whenComplete((result, error) -> {
                    ExchangeResult finalResult = error != null || result == null
                            ? new ExchangeResult(ExchangeStatus.FAILED, null, outcome.message())
                            : result.isSuccess() ? outcome : result;
                    if (!manager.scheduleOnGameThread(location, "finish rolled back exchange",
                            () -> finish(playerId, future, finalResult))) {
                        finish(playerId, future, finalResult);
                    }
                });
    }

    private static final int PLAYER_HOTBAR_SLOT_COUNT = 9;

    private boolean markBusy(Player player, UUID playerId) {
        if (!busyPlayers.add(playerId)) {
            return false;
        }
        activePlayers.put(playerId, player);
        return true;
    }

    private void releaseBusy(UUID playerId) {
        busyPlayers.remove(playerId);
        activePlayers.remove(playerId);
    }

    private boolean isOriginalPlayer(UUID playerId, Player player) {
        return player != null && player == activePlayers.get(playerId);
    }

    private boolean isExpectedMenuValid(Player player, MusicCenterMenu expectedMenu) {
        if (expectedMenu == null) {
            return true;
        }
        if (player == null || !player.isOnline() || !manager.isAvailable()) {
            return false;
        }
        MusicCenterMenuManager menuManager = manager.menuManager();
        if (menuManager == null || !menuManager.isActiveSession(player, expectedMenu)) {
            return false;
        }
        if (!manager.isCenterInstanceIntact(expectedMenu.centerId())) {
            return false;
        }
        MusicCenterAccessService access = manager.accessService();
        return access != null && access.check(player, expectedMenu.centerLocation()).allowed();
    }

    private static boolean isEmptyCursor(Player player) {
        ItemStack cursor = player.getItemOnCursor();
        return cursor == null || cursor.getType().isAir();
    }

    private static boolean inventoryContains(Player player, byte[] data) {
        if (player == null) {
            return false;
        }
        for (int slot = 0; slot < PLAYER_STORAGE_SLOT_COUNT; slot++) {
            if (matchesAny(player.getInventory().getItem(slot), data)) {
                return true;
            }
        }
        return matchesAny(player.getInventory().getItemInOffHand(), data);
    }

    private void consumeMaterializedCursor(MusicCenterMenu expectedMenu) {
        if (expectedMenu == null) {
            return;
        }
        MusicCenterMenuManager menuManager = manager.menuManager();
        if (menuManager != null) {
            menuManager.consumeMaterializedCursor(expectedMenu);
        }
    }

    private void resolveRejectedCursorDeposit(UUID playerId, Location location,
                                              CompletableFuture<ExchangeResult> future, JournalEntry operation,
                                              byte[] data, ExchangeResult outcome,
                                              MusicCenterMenu expectedMenu) {
        Player player = playerLookup.apply(playerId);
        if (player == null || !player.isOnline() || !isOriginalPlayer(playerId, player)) {
            disputeAndFinish(playerId, location, future, operation.id(),
                    "Cursor deposit rejected while player is offline or replaced");
            return;
        }
        MusicCenterMenuManager menuManager = manager.menuManager();
        boolean active = expectedMenu != null && menuManager != null
                && menuManager.isActiveSession(player, expectedMenu);
        if (active && matches(player.getItemOnCursor(), data)) {
            abortDepositAndFinish(playerId, location, future, operation, outcome);
            return;
        }
        if (inventoryContains(player, data)) {
            try {
                player.saveData();
            } catch (RuntimeException e) {
                logger.log(Level.SEVERE, "Failed to save returned cursor item player=" + playerId, e);
                disputeAndFinish(playerId, location, future, operation.id(),
                        "Cursor deposit rejected and player data save failed");
                return;
            }
            abortDepositAndFinish(playerId, location, future, operation, outcome);
            return;
        }
        disputeAndFinish(playerId, location, future, operation.id(),
                "Cursor deposit rejected and item location is unknown");
    }

    private ExchangeResult ensurePostMutationCommitOutcome(UUID journalId, ExchangeResult result,
                                                           Throwable error, String context) {
        if (error == null && result != null && result.isSuccess()) {
            return result;
        }
        String detail = error != null ? error.getMessage()
                : result == null ? "no result" : result.status() + " " + result.message();
        String reason = context + ": " + detail;
        manager.submitDatabaseTask("dispute post-mutation journal=" + journalId,
                () -> exchange.disputeOperation(journalId, reason));
        return new ExchangeResult(ExchangeStatus.DISPUTED, result == null ? null : result.operation(),
                reason);
    }

    private void disputeReplacementPairAndFinish(UUID playerId, Location location,
                                                 CompletableFuture<ExchangeResult> future,
                                                 UUID pendingJournalId, UUID withdrawJournalId,
                                                 String reason, MusicCenterMenu expectedMenu) {
        consumeMaterializedCursor(expectedMenu);
        manager.submitDatabaseTask("dispute replacement pair pending=" + pendingJournalId
                        + " withdraw=" + withdrawJournalId, () -> {
                    exchange.disputeOperation(withdrawJournalId, reason);
                    exchange.disputeOperation(pendingJournalId, reason);
                    return null;
                })
                .whenComplete((ignored, error) -> {
                    ExchangeResult outcome = new ExchangeResult(ExchangeStatus.DISPUTED, null, reason);
                    if (!manager.scheduleOnGameThread(location, "finish disputed replacement extraction",
                            () -> finish(playerId, future, outcome))) {
                        finish(playerId, future, outcome);
                    }
                });
    }

    private void restoreCursor(Player player, byte[] data) {
        try {
            player.setItemOnCursor(MusicCenterItemCodec.deserialize(data));
        } catch (RuntimeException e) {
            logger.log(Level.SEVERE, "Failed to restore cursor item player=" + player.getUniqueId(), e);
        }
    }

    private static boolean clearCursor(Player player) {
        try {
            player.setItemOnCursor(null);
            ItemStack after = player.getItemOnCursor();
            return after == null || after.getType().isAir();
        } catch (RuntimeException e) {
            return false;
        }
    }

    private boolean restoreSlotAny(Player player, int slot, byte[] snapshot) {
        try {
            ItemStack restore = snapshot == null ? null : MusicCenterItemCodec.deserialize(snapshot);
            player.getInventory().setItem(slot, restore);
            ItemStack after = player.getInventory().getItem(slot);
            if (snapshot == null) {
                return after == null || after.getType().isAir();
            }
            return matchesAny(after, snapshot);
        } catch (RuntimeException e) {
            logger.log(Level.SEVERE, "Failed to restore player inventory slot player=" + player.getUniqueId()
                    + " slot=" + slot, e);
            return false;
        }
    }

    private static boolean matchesAny(ItemStack stack, byte[] snapshot) {
        if (snapshot == null) {
            return stack == null || stack.getType().isAir();
        }
        if (stack == null || stack.getType().isAir()) {
            return false;
        }
        try {
            return Arrays.equals(MusicCenterItemCodec.serialize(stack), snapshot);
        } catch (RuntimeException e) {
            return false;
        }
    }

    private CompletableFuture<ExchangeResult> beginWithdrawAt(Player player, UUID centerId, int centerSlot,
                                                              int reservedSlot, MusicCenterMenu expectedMenu) {
        UUID playerId = player.getUniqueId();
        if (!markBusy(player, playerId)) {
            return CompletableFuture.completedFuture(rejected(ExchangeStatus.REJECTED_INVALID, "Exchange already in progress"));
        }
        Location location;
        try {
            location = player.getLocation().clone();
        } catch (RuntimeException e) {
            releaseBusy(playerId);
            logger.log(Level.SEVERE, "Failed to read withdrawal player location player=" + playerId, e);
            return CompletableFuture.completedFuture(failed("Failed to read player location"));
        }
        CompletableFuture<ExchangeResult> future = new CompletableFuture<>();
        manager.submitDatabaseTask("begin player withdrawal player=" + playerId,
                        () -> exchange.beginWithdraw(centerId, playerId, centerSlot))
                .whenComplete((begun, error) -> {
                    boolean scheduled = manager.scheduleOnGameThread(location, "handle player withdrawal start",
                            () -> safeRun(playerId, future, "handle player withdrawal start", () ->
                                    handleWithdrawStarted(playerId, reservedSlot, location, future, begun, error,
                                            expectedMenu)));
                    if (!scheduled) {
                        if (begun != null && begun.isSuccess()) {
                            rollbackWithdrawAndFinish(playerId, location, future, begun.operation(),
                                    failed("Scheduler rejected withdrawal handling"));
                        } else {
                            finish(playerId, future, error != null || begun == null
                                    ? failed("Withdrawal start failed: "
                                    + (error == null ? "scheduler rejected handling" : error.getMessage()))
                                    : begun);
                        }
                    }
                });
        return future;
    }

    private void safeRun(UUID playerId, CompletableFuture<ExchangeResult> future, String context, Runnable action) {
        try {
            action.run();
        } catch (RuntimeException e) {
            logger.log(Level.SEVERE, "Music center player exchange failed during " + context
                    + " player=" + playerId, e);
            finish(playerId, future, failed(context + " failed"));
        }
    }

    private void handleDepositScheduleRejected(UUID playerId, Location location,
                                               CompletableFuture<ExchangeResult> future,
                                               ExchangeResult prepared, Throwable error) {
        if (prepared != null && prepared.isSuccess()) {
            JournalEntry operation = prepared.operation();
            manager.submitDatabaseTask("abort deposit after scheduler failure journal=" + operation.id(),
                            () -> exchange.abortPreparedDeposit(operation.id(),
                                    "Region scheduler rejected deposit handling"))
                    .whenComplete((ignored, abortError) ->
                            finish(playerId, future, failed("Scheduler rejected deposit handling")));
            return;
        }
        finish(playerId, future, error != null || prepared == null
                ? failed("Deposit preparation failed: "
                + (error == null ? "scheduler rejected handling" : error.getMessage()))
                : prepared);
    }

    private void handleDepositPrepared(UUID playerId, int playerSlot, UUID centerId, Location location,
                                       CompletableFuture<ExchangeResult> future, byte[] data,
                                       ExchangeResult prepared, Throwable error, MusicCenterMenu expectedMenu) {
        if (error != null || prepared == null) {
            finish(playerId, future, failed("Deposit preparation failed: "
                    + (error == null ? "no result" : error.getMessage())));
            return;
        }
        if (!prepared.isSuccess()) {
            finish(playerId, future, prepared);
            return;
        }
        JournalEntry operation = prepared.operation();
        Player player = playerLookup.apply(playerId);
        if (player == null || !player.isOnline() || !isOriginalPlayer(playerId, player)) {
            abortDepositAndFinish(playerId, location, future, operation,
                    rejected(ExchangeStatus.REJECTED_NOT_FOUND, "Player left before deposit"));
            return;
        }
        if (!manager.isCenterInstanceIntact(centerId) || !isExpectedMenuValid(player, expectedMenu)) {
            abortDepositAndFinish(playerId, location, future, operation,
                    rejected(ExchangeStatus.REJECTED_CENTER_NOT_READY,
                            "Music center instance is no longer available"));
            return;
        }
        ItemStack current;
        try {
            current = player.getInventory().getItem(playerSlot);
        } catch (RuntimeException e) {
            logger.log(Level.SEVERE, "Failed to read player deposit slot player=" + playerId
                    + " journal=" + operation.id(), e);
            abortDepositAndFinish(playerId, location, future, operation,
                    failed("Failed to read player inventory slot"));
            return;
        }
        if (!matches(current, data)) {
            abortDepositAndFinish(playerId, location, future, operation,
                    rejected(ExchangeStatus.REJECTED_INVALID, "Player inventory changed before deposit"));
            return;
        }
        try {
            player.getInventory().setItem(playerSlot, null);
        } catch (RuntimeException e) {
            logger.log(Level.SEVERE, "Failed to remove player deposit item player=" + playerId
                    + " journal=" + operation.id(), e);
            boolean restored = restoreSlot(player, playerSlot, data);
            if (restored) {
                abortDepositAndFinish(playerId, location, future, operation,
                        rejected(ExchangeStatus.REJECTED_INVALID, "Failed to remove deposit item"));
            } else {
                disputeAndFinish(playerId, location, future, operation.id(),
                        "Unknown inventory state after failed deposit removal");
            }
            return;
        }
        try {
            player.saveData();
        } catch (RuntimeException e) {
            logger.log(Level.SEVERE, "Failed to save player data during deposit player=" + playerId
                    + " journal=" + operation.id(), e);
            restoreSlot(player, playerSlot, data);
            disputeAndFinish(playerId, location, future, operation.id(), "Player data save failed");
            return;
        }
        manager.submitDatabaseTask("commit player deposit journal=" + operation.id(),
                        () -> exchange.commitDeposit(operation.id()))
                .whenComplete((result, commitError) -> {
                    ExchangeResult finalResult = ensurePostMutationCommitOutcome(operation.id(), result,
                            commitError, "Deposit confirmation failed");
                    if (!manager.scheduleOnGameThread(location, "finish player deposit",
                            () -> finish(playerId, future, finalResult))) {
                        finish(playerId, future, finalResult);
                    }
                });
    }

    private void handleWithdrawStarted(UUID playerId, int reservedSlot, Location location,
                                       CompletableFuture<ExchangeResult> future,
                                       ExchangeResult begun, Throwable error, MusicCenterMenu expectedMenu) {
        if (error != null || begun == null) {
            finish(playerId, future, failed("Withdrawal start failed: "
                    + (error == null ? "no result" : error.getMessage())));
            return;
        }
        if (!begun.isSuccess()) {
            finish(playerId, future, begun);
            return;
        }
        JournalEntry operation = begun.operation();
        Player player = playerLookup.apply(playerId);
        if (player == null || !player.isOnline() || !isOriginalPlayer(playerId, player)) {
            rollbackWithdrawAndFinish(playerId, location, future, operation,
                    rejected(ExchangeStatus.REJECTED_NOT_FOUND, "Player left before withdrawal"));
            return;
        }
        if (!isExpectedMenuValid(player, expectedMenu)
                || (expectedMenu != null && !isEmptyCursor(player))) {
            rollbackWithdrawAndFinish(playerId, location, future, operation,
                    rejected(ExchangeStatus.REJECTED_INVALID,
                            "Music center session or cursor changed before withdrawal"));
            return;
        }
        if (operation.items().isEmpty()) {
            disputeAndFinish(playerId, location, future, operation.id(), "Withdrawal journal has no item");
            return;
        }
        ItemStack reserved;
        try {
            reserved = player.getInventory().getItem(reservedSlot);
        } catch (RuntimeException e) {
            logger.log(Level.SEVERE, "Failed to read reserved withdrawal slot player=" + playerId
                    + " journal=" + operation.id(), e);
            rollbackWithdrawAndFinish(playerId, location, future, operation,
                    rejected(ExchangeStatus.REJECTED_INVALID, "Failed to inspect player inventory"));
            return;
        }
        if (reserved != null && !reserved.getType().isAir()) {
            rollbackWithdrawAndFinish(playerId, location, future, operation,
                    rejected(ExchangeStatus.REJECTED_SLOT_OCCUPIED, "Reserved inventory slot was overwritten"));
            return;
        }
        ItemStack stack;
        try {
            stack = MusicCenterItemCodec.deserialize(operation.items().getFirst().itemData());
        } catch (RuntimeException e) {
            logger.log(Level.SEVERE, "Failed to deserialize withdrawal journal=" + operation.id(), e);
            disputeAndFinish(playerId, location, future, operation.id(), "Failed to restore item snapshot");
            return;
        }
        try {
            player.getInventory().setItem(reservedSlot, stack);
        } catch (RuntimeException e) {
            logger.log(Level.SEVERE, "Failed to give withdrawal item player=" + playerId
                    + " journal=" + operation.id(), e);
            if (clearSlot(player, reservedSlot)) {
                rollbackWithdrawAndFinish(playerId, location, future, operation,
                        rejected(ExchangeStatus.REJECTED_INVALID, "Failed to give withdrawal item"));
            } else {
                disputeAndFinish(playerId, location, future, operation.id(),
                        "Unknown inventory state after failed withdrawal set");
            }
            return;
        }
        try {
            player.saveData();
        } catch (RuntimeException e) {
            logger.log(Level.SEVERE, "Failed to save player data during withdrawal player=" + playerId
                    + " journal=" + operation.id(), e);
            boolean cleared = clearSlot(player, reservedSlot);
            disputeAndFinish(playerId, location, future, operation.id(), cleared
                    ? "Player data save failed"
                    : "Player data save and inventory cleanup failed");
            return;
        }
        manager.submitDatabaseTask("commit player withdrawal journal=" + operation.id(),
                        () -> exchange.commitWithdraw(operation.id()))
                .whenComplete((result, commitError) -> {
                    ExchangeResult finalResult = ensurePostMutationCommitOutcome(operation.id(), result,
                            commitError, "Withdrawal confirmation failed");
                    if (!manager.scheduleOnGameThread(location, "finish player withdrawal",
                            () -> finish(playerId, future, finalResult))) {
                        finish(playerId, future, finalResult);
                    }
                });
    }

    private void abortDepositAndFinish(UUID playerId, Location location,
                                       CompletableFuture<ExchangeResult> future, JournalEntry operation,
                                       ExchangeResult outcome) {
        manager.submitDatabaseTask("abort prepared deposit journal=" + operation.id(),
                        () -> exchange.abortPreparedDeposit(operation.id(), outcome.message()))
                .whenComplete((ignored, error) -> {
                    if (!manager.scheduleOnGameThread(location, "finish aborted deposit",
                            () -> finish(playerId, future, outcome))) {
                        finish(playerId, future, outcome);
                    }
                });
    }

    private void rollbackWithdrawAndFinish(UUID playerId, Location location,
                                           CompletableFuture<ExchangeResult> future, JournalEntry operation,
                                           ExchangeResult outcome) {
        manager.submitDatabaseTask("rollback withdrawal journal=" + operation.id(),
                        () -> exchange.rollbackWithdraw(operation.id(), outcome.message()))
                .whenComplete((result, error) -> {
                    ExchangeResult finalResult = error != null || result == null
                            ? new ExchangeResult(ExchangeStatus.FAILED, null, outcome.message())
                            : result.isSuccess() ? outcome : result;
                    if (!manager.scheduleOnGameThread(location, "finish rolled back withdrawal",
                            () -> finish(playerId, future, finalResult))) {
                        finish(playerId, future, finalResult);
                    }
                });
    }

    private void disputeAndFinish(UUID playerId, Location location,
                                  CompletableFuture<ExchangeResult> future, UUID journalId, String reason) {
        manager.submitDatabaseTask("dispute exchange journal=" + journalId,
                        () -> exchange.disputeOperation(journalId, reason))
                .whenComplete((result, error) -> {
                    ExchangeResult finalResult = error != null || result == null
                            ? new ExchangeResult(ExchangeStatus.FAILED, null, reason)
                            : result;
                    if (!manager.scheduleOnGameThread(location, "finish disputed exchange",
                            () -> finish(playerId, future, finalResult))) {
                        finish(playerId, future, finalResult);
                    }
                });
    }

    private void finish(UUID playerId, CompletableFuture<ExchangeResult> future, ExchangeResult result) {
        releaseBusy(playerId);
        future.complete(result);
    }

    private boolean restoreSlot(Player player, int slot, byte[] snapshot) {
        try {
            if (matches(player.getInventory().getItem(slot), snapshot)) {
                return true;
            }
            player.getInventory().setItem(slot, MusicCenterItemCodec.deserialize(snapshot));
            return matches(player.getInventory().getItem(slot), snapshot);
        } catch (RuntimeException e) {
            logger.log(Level.SEVERE, "Failed to restore player inventory slot player=" + player.getUniqueId()
                    + " slot=" + slot, e);
            return false;
        }
    }

    private boolean clearSlot(Player player, int slot) {
        try {
            player.getInventory().setItem(slot, null);
            ItemStack after = player.getInventory().getItem(slot);
            return after == null || after.getType().isAir();
        } catch (RuntimeException e) {
            logger.log(Level.SEVERE, "Failed to clear player inventory slot player=" + player.getUniqueId()
                    + " slot=" + slot, e);
            return false;
        }
    }

    private static boolean matches(ItemStack stack, byte[] snapshot) {
        if (stack == null || stack.getType().isAir() || stack.getAmount() != 1) {
            return false;
        }
        try {
            return Arrays.equals(MusicCenterItemCodec.serialize(stack), snapshot);
        } catch (RuntimeException e) {
            return false;
        }
    }

    private static ExchangeResult failed(String message) {
        return new ExchangeResult(ExchangeStatus.FAILED, null, message);
    }

    private static ExchangeResult rejected(ExchangeStatus status, String message) {
        return new ExchangeResult(status, null, message);
    }
}
