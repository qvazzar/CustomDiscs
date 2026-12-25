package me.Navoei.customdiscsplugin.musiccenter.bukkit;

import me.Navoei.customdiscsplugin.musiccenter.ExchangeResult;
import me.Navoei.customdiscsplugin.musiccenter.ExchangeStatus;
import me.Navoei.customdiscsplugin.musiccenter.JournalEntry;
import me.Navoei.customdiscsplugin.musiccenter.MusicCenterExchangeService;
import me.Navoei.customdiscsplugin.musiccenter.MusicCenterRepository;

import org.bukkit.Bukkit;
import org.bukkit.Location;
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
        if (!busyPlayers.add(playerId)) {
            return CompletableFuture.completedFuture(rejected(ExchangeStatus.REJECTED_INVALID, "Exchange already in progress"));
        }
        ItemStack stack;
        try {
            stack = player.getInventory().getItem(playerSlot);
        } catch (RuntimeException e) {
            busyPlayers.remove(playerId);
            logger.log(Level.SEVERE, "Failed to read deposit item player=" + playerId, e);
            return CompletableFuture.completedFuture(failed("Failed to read player inventory slot"));
        }
        if (!MusicCenterDiscEligibility.isSupportedDisc(stack) || stack.getAmount() != 1) {
            busyPlayers.remove(playerId);
            return CompletableFuture.completedFuture(rejected(ExchangeStatus.REJECTED_INVALID, "Not a single supported disc"));
        }
        byte[] data;
        try {
            data = MusicCenterItemCodec.serialize(stack);
        } catch (RuntimeException e) {
            busyPlayers.remove(playerId);
            logger.log(Level.SEVERE, "Failed to serialize deposit item player=" + playerId, e);
            return CompletableFuture.completedFuture(failed("Failed to snapshot item"));
        }
        Location location;
        try {
            location = player.getLocation().clone();
        } catch (RuntimeException e) {
            busyPlayers.remove(playerId);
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
                                            data, prepared, error)));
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
        return beginWithdrawAt(player, centerId, centerSlot, reservedSlot);
    }

    /**
     * Moves a disc from a center slot into a specific player storage slot. Used by the virtual menu so the item
     * never has to be placed on the player's real cursor.
     */
    public CompletableFuture<ExchangeResult> withdrawToSlot(Player player, UUID centerId, int centerSlot,
                                                             int playerSlot) {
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
        return beginWithdrawAt(player, centerId, centerSlot, playerSlot);
    }

    private CompletableFuture<ExchangeResult> beginWithdrawAt(Player player, UUID centerId, int centerSlot,
                                                              int reservedSlot) {
        UUID playerId = player.getUniqueId();
        if (!busyPlayers.add(playerId)) {
            return CompletableFuture.completedFuture(rejected(ExchangeStatus.REJECTED_INVALID, "Exchange already in progress"));
        }
        Location location;
        try {
            location = player.getLocation().clone();
        } catch (RuntimeException e) {
            busyPlayers.remove(playerId);
            logger.log(Level.SEVERE, "Failed to read withdrawal player location player=" + playerId, e);
            return CompletableFuture.completedFuture(failed("Failed to read player location"));
        }
        CompletableFuture<ExchangeResult> future = new CompletableFuture<>();
        manager.submitDatabaseTask("begin player withdrawal player=" + playerId,
                        () -> exchange.beginWithdraw(centerId, playerId, centerSlot))
                .whenComplete((begun, error) -> {
                    boolean scheduled = manager.scheduleOnGameThread(location, "handle player withdrawal start",
                            () -> safeRun(playerId, future, "handle player withdrawal start", () ->
                                    handleWithdrawStarted(playerId, reservedSlot, location, future, begun, error)));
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
                                       ExchangeResult prepared, Throwable error) {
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
        if (player == null || !player.isOnline()) {
            abortDepositAndFinish(playerId, location, future, operation,
                    rejected(ExchangeStatus.REJECTED_NOT_FOUND, "Player left before deposit"));
            return;
        }
        if (!manager.isCenterInstanceIntact(centerId)) {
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
                    ExchangeResult finalResult = commitError != null || result == null
                            ? failed("Deposit confirmation failed")
                            : result;
                    if (!manager.scheduleOnGameThread(location, "finish player deposit",
                            () -> finish(playerId, future, finalResult))) {
                        finish(playerId, future, finalResult);
                    }
                });
    }

    private void handleWithdrawStarted(UUID playerId, int reservedSlot, Location location,
                                       CompletableFuture<ExchangeResult> future,
                                       ExchangeResult begun, Throwable error) {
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
        if (player == null || !player.isOnline()) {
            rollbackWithdrawAndFinish(playerId, location, future, operation,
                    rejected(ExchangeStatus.REJECTED_NOT_FOUND, "Player left before withdrawal"));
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
                    failed("Failed to inspect player inventory"));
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
                    ExchangeResult finalResult = commitError != null || result == null
                            ? failed("Withdrawal confirmation failed")
                            : result;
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
        busyPlayers.remove(playerId);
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
