package me.Navoei.customdiscsplugin.musiccenter.bukkit;

import me.Navoei.customdiscsplugin.musiccenter.ExchangeResult;
import me.Navoei.customdiscsplugin.musiccenter.ExchangeStatus;
import me.Navoei.customdiscsplugin.musiccenter.JournalEntry;
import me.Navoei.customdiscsplugin.musiccenter.JournalItem;
import me.Navoei.customdiscsplugin.musiccenter.JournalOperationType;
import me.Navoei.customdiscsplugin.musiccenter.JournalState;
import me.Navoei.customdiscsplugin.musiccenter.MusicCenterExchangeService;

import org.bukkit.Location;
import org.bukkit.Material;
import org.bukkit.entity.Player;
import org.bukkit.inventory.ItemStack;
import org.bukkit.inventory.PlayerInventory;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockbukkit.mockbukkit.MockBukkit;

import java.util.List;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.function.Supplier;
import java.util.logging.Level;
import java.util.logging.Logger;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class MusicCenterPlayerExchangeTest {

    private final Logger logger = quietLogger();
    private MusicCenterManager manager;
    private MusicCenterExchangeService exchange;
    private MusicCenterPlayerExchange playerExchange;
    private Player player;
    private PlayerInventory inventory;

    @BeforeEach
    void setUp() {
        MockBukkit.mock();
        manager = mock(MusicCenterManager.class);
        exchange = mock(MusicCenterExchangeService.class);
        player = mock(Player.class);
        inventory = mock(PlayerInventory.class);
        playerExchange = new MusicCenterPlayerExchange(manager, exchange, logger, id -> player);
        when(manager.isAvailable()).thenReturn(true);
        when(manager.isCenterInstanceIntact(any())).thenReturn(true);
        when(manager.submitDatabaseTask(anyString(), any())).thenAnswer(invocation -> {
            Supplier<?> supplier = invocation.getArgument(1);
            return CompletableFuture.completedFuture(supplier.get());
        });
        UUID playerId = UUID.randomUUID();
        when(player.getUniqueId()).thenReturn(playerId);
        when(player.isOnline()).thenReturn(true);
        when(player.getInventory()).thenReturn(inventory);
        when(player.getLocation()).thenReturn(new Location(null, 0, 0, 0));
        when(inventory.getSize()).thenReturn(41);
    }

    @AfterEach
    void tearDown() {
        MockBukkit.unmock();
    }

    @Test
    void deposit_schedulerRefusal_abortsAndReleasesBusy() {
        UUID centerId = UUID.randomUUID();
        ItemStack disc = new ItemStack(Material.MUSIC_DISC_CAT);
        when(inventory.getItem(0)).thenReturn(disc);
        JournalEntry operation = operation(JournalOperationType.DEPOSIT, centerId, 0, null,
                new JournalItem(UUID.randomUUID(), 0, MusicCenterItemCodec.serialize(disc)));
        when(exchange.prepareDeposit(any(), any(), any(int.class), any()))
                .thenReturn(new ExchangeResult(ExchangeStatus.OK, operation, null));
        when(exchange.abortPreparedDeposit(any(), anyString()))
                .thenReturn(new ExchangeResult(ExchangeStatus.OK, operation, null));
        when(manager.scheduleOnGameThread(any(), anyString(), any())).thenReturn(false);

        ExchangeResult result = playerExchange.deposit(player, centerId, 0, 0).join();
        assertEquals(ExchangeStatus.FAILED, result.status());
        verify(exchange).abortPreparedDeposit(operation.id(), "Region scheduler rejected deposit handling");

        ExchangeResult second = playerExchange.deposit(player, centerId, 0, 0).join();
        assertNotEquals("Exchange already in progress", second.message());
    }

    @Test
    void deposit_changedCenterInstance_abortsWithoutRemovingItem() {
        UUID centerId = UUID.randomUUID();
        ItemStack disc = new ItemStack(Material.MUSIC_DISC_CAT);
        when(inventory.getItem(0)).thenReturn(disc);
        JournalEntry operation = operation(JournalOperationType.DEPOSIT, centerId, 0, null,
                new JournalItem(UUID.randomUUID(), 0, MusicCenterItemCodec.serialize(disc)));
        when(exchange.prepareDeposit(any(), any(), any(int.class), any()))
                .thenReturn(new ExchangeResult(ExchangeStatus.OK, operation, null));
        when(exchange.abortPreparedDeposit(any(), anyString()))
                .thenReturn(new ExchangeResult(ExchangeStatus.OK, operation, null));
        when(manager.isCenterInstanceIntact(any())).thenReturn(false);
        when(manager.scheduleOnGameThread(any(), anyString(), any())).thenAnswer(invocation -> {
            Runnable task = invocation.getArgument(2);
            task.run();
            return true;
        });

        ExchangeResult result = playerExchange.deposit(player, centerId, 0, 0).join();
        assertEquals(ExchangeStatus.REJECTED_CENTER_NOT_READY, result.status());
        verify(inventory, never()).setItem(any(int.class), any());
        verify(player, never()).saveData();
        verify(exchange).abortPreparedDeposit(operation.id(), "Music center instance is no longer available");

        ExchangeResult second = playerExchange.deposit(player, centerId, 0, 0).join();
        assertNotEquals("Exchange already in progress", second.message());
    }

    @Test
    void deposit_setItemThrows_restoresSlotAndReleasesBusy() {
        UUID centerId = UUID.randomUUID();
        ItemStack disc = new ItemStack(Material.MUSIC_DISC_CAT);
        when(inventory.getItem(0)).thenReturn(disc);
        JournalEntry operation = operation(JournalOperationType.DEPOSIT, centerId, 0, null,
                new JournalItem(UUID.randomUUID(), 0, MusicCenterItemCodec.serialize(disc)));
        when(exchange.prepareDeposit(any(), any(), any(int.class), any()))
                .thenReturn(new ExchangeResult(ExchangeStatus.OK, operation, null));
        when(exchange.abortPreparedDeposit(any(), anyString()))
                .thenReturn(new ExchangeResult(ExchangeStatus.OK, operation, null));
        when(manager.scheduleOnGameThread(any(), anyString(), any())).thenAnswer(invocation -> {
            Runnable task = invocation.getArgument(2);
            task.run();
            return true;
        });
        doThrow(new RuntimeException("set failed")).when(inventory).setItem(0, null);

        ExchangeResult result = playerExchange.deposit(player, centerId, 0, 0).join();
        assertEquals(ExchangeStatus.REJECTED_INVALID, result.status());
        verify(inventory).setItem(0, null);
        verify(player, never()).saveData();
        verify(exchange).abortPreparedDeposit(operation.id(), "Failed to remove deposit item");

        ExchangeResult second = playerExchange.deposit(player, centerId, 0, 0).join();
        assertNotEquals("Exchange already in progress", second.message());
    }

    @Test
    void deposit_saveDataThrows_disputesAndReleasesBusy() {
        UUID centerId = UUID.randomUUID();
        ItemStack disc = new ItemStack(Material.MUSIC_DISC_CAT);
        when(inventory.getItem(0)).thenReturn(disc);
        JournalEntry operation = operation(JournalOperationType.DEPOSIT, centerId, 0, null,
                new JournalItem(UUID.randomUUID(), 0, MusicCenterItemCodec.serialize(disc)));
        when(exchange.prepareDeposit(any(), any(), any(int.class), any()))
                .thenReturn(new ExchangeResult(ExchangeStatus.OK, operation, null));
        when(exchange.disputeOperation(any(), anyString()))
                .thenReturn(new ExchangeResult(ExchangeStatus.DISPUTED, operation, "Player data save failed"));
        when(manager.scheduleOnGameThread(any(), anyString(), any())).thenAnswer(invocation -> {
            Runnable task = invocation.getArgument(2);
            task.run();
            return true;
        });
        doThrow(new RuntimeException("save failed")).when(player).saveData();

        ExchangeResult result = playerExchange.deposit(player, centerId, 0, 0).join();
        assertEquals(ExchangeStatus.DISPUTED, result.status());
        verify(exchange).disputeOperation(operation.id(), "Player data save failed");

        ExchangeResult second = playerExchange.deposit(player, centerId, 0, 0).join();
        assertNotEquals("Exchange already in progress", second.message());
    }

    @Test
    void withdraw_schedulerRefusal_rollsBackAndReleasesBusy() {
        UUID centerId = UUID.randomUUID();
        ItemStack disc = new ItemStack(Material.MUSIC_DISC_CAT);
        when(inventory.firstEmpty()).thenReturn(0);
        JournalEntry operation = operation(JournalOperationType.WITHDRAW, centerId, null, 0,
                new JournalItem(UUID.randomUUID(), 0, MusicCenterItemCodec.serialize(disc)));
        when(exchange.beginWithdraw(any(), any(), any(int.class)))
                .thenReturn(new ExchangeResult(ExchangeStatus.OK, operation, null));
        when(exchange.rollbackWithdraw(any(), anyString()))
                .thenReturn(new ExchangeResult(ExchangeStatus.OK, operation, null));
        when(manager.scheduleOnGameThread(any(), anyString(), any())).thenReturn(false);

        ExchangeResult result = playerExchange.withdraw(player, centerId, 0).join();
        assertEquals(ExchangeStatus.FAILED, result.status());
        verify(exchange).rollbackWithdraw(operation.id(), "Scheduler rejected withdrawal handling");

        ExchangeResult second = playerExchange.withdraw(player, centerId, 0).join();
        assertNotEquals("Exchange already in progress", second.message());
    }

    @Test
    void withdraw_setItemThrows_clearsSlotRollsBackAndReleasesBusy() {
        UUID centerId = UUID.randomUUID();
        ItemStack disc = new ItemStack(Material.MUSIC_DISC_CAT);
        when(inventory.firstEmpty()).thenReturn(0);
        when(inventory.getItem(0)).thenReturn(null);
        JournalEntry operation = operation(JournalOperationType.WITHDRAW, centerId, null, 0,
                new JournalItem(UUID.randomUUID(), 0, MusicCenterItemCodec.serialize(disc)));
        when(exchange.beginWithdraw(any(), any(), any(int.class)))
                .thenReturn(new ExchangeResult(ExchangeStatus.OK, operation, null));
        when(exchange.rollbackWithdraw(any(), anyString()))
                .thenReturn(new ExchangeResult(ExchangeStatus.OK, operation, null));
        when(manager.scheduleOnGameThread(any(), anyString(), any())).thenAnswer(invocation -> {
            Runnable task = invocation.getArgument(2);
            task.run();
            return true;
        });
        doThrow(new RuntimeException("set failed")).doNothing().when(inventory).setItem(any(int.class), any());

        ExchangeResult result = playerExchange.withdraw(player, centerId, 0).join();
        assertEquals(ExchangeStatus.REJECTED_INVALID, result.status());
        verify(exchange).rollbackWithdraw(operation.id(), "Failed to give withdrawal item");
        verify(player, never()).saveData();

        ExchangeResult second = playerExchange.withdraw(player, centerId, 0).join();
        assertNotEquals("Exchange already in progress", second.message());
    }

    @Test
    void withdraw_saveDataThrows_disputesAndReleasesBusy() {
        UUID centerId = UUID.randomUUID();
        ItemStack disc = new ItemStack(Material.MUSIC_DISC_CAT);
        when(inventory.firstEmpty()).thenReturn(0);
        when(inventory.getItem(0)).thenReturn(null);
        JournalEntry operation = operation(JournalOperationType.WITHDRAW, centerId, null, 0,
                new JournalItem(UUID.randomUUID(), 0, MusicCenterItemCodec.serialize(disc)));
        when(exchange.beginWithdraw(any(), any(), any(int.class)))
                .thenReturn(new ExchangeResult(ExchangeStatus.OK, operation, null));
        when(exchange.disputeOperation(any(), anyString()))
                .thenReturn(new ExchangeResult(ExchangeStatus.DISPUTED, operation, "Player data save failed"));
        when(manager.scheduleOnGameThread(any(), anyString(), any())).thenAnswer(invocation -> {
            Runnable task = invocation.getArgument(2);
            task.run();
            return true;
        });
        doThrow(new RuntimeException("save failed")).when(player).saveData();

        ExchangeResult result = playerExchange.withdraw(player, centerId, 0).join();
        assertEquals(ExchangeStatus.DISPUTED, result.status());
        verify(exchange).disputeOperation(operation.id(), "Player data save failed");

        ExchangeResult second = playerExchange.withdraw(player, centerId, 0).join();
        assertNotEquals("Exchange already in progress", second.message());
    }

    @Test
    void withdrawToSlotReplacing_commitRejected_disputesAndReportsUncertainOutcome() {
        UUID centerId = UUID.randomUUID();
        ItemStack centerDisc = new ItemStack(Material.MUSIC_DISC_CAT);
        ItemStack replaced = new ItemStack(Material.STONE, 4);
        when(inventory.getItem(1)).thenReturn(replaced);
        JournalEntry operation = operation(JournalOperationType.WITHDRAW, centerId, 0, null,
                new JournalItem(UUID.randomUUID(), 0, MusicCenterItemCodec.serialize(centerDisc)));
        when(exchange.beginWithdraw(any(), any(), any(int.class)))
                .thenReturn(new ExchangeResult(ExchangeStatus.OK, operation, null));
        when(exchange.commitWithdraw(operation.id()))
                .thenReturn(new ExchangeResult(ExchangeStatus.REJECTED_INVALID, operation, "late rejection"));
        when(manager.scheduleOnGameThread(any(), anyString(), any())).thenAnswer(invocation -> {
            Runnable task = invocation.getArgument(2);
            task.run();
            return true;
        });

        ExchangeResult result = playerExchange.withdrawToSlotReplacing(player, centerId, 0, 1).join();
        assertEquals(ExchangeStatus.DISPUTED, result.status());
        verify(inventory).setItem(1, centerDisc);
        verify(player).setItemOnCursor(any(ItemStack.class));
        verify(exchange).disputeOperation(operation.id(),
                "Withdrawal confirmation failed: REJECTED_INVALID late rejection");
    }

    @Test
    void withdrawToSlotReplacing_inactiveMenuSession_rollsBackWithoutTouchingInventoryOrCursor() {
        UUID centerId = UUID.randomUUID();
        ItemStack centerDisc = new ItemStack(Material.MUSIC_DISC_CAT);
        ItemStack replaced = new ItemStack(Material.STONE, 4);
        when(inventory.getItem(1)).thenReturn(replaced);
        JournalEntry operation = operation(JournalOperationType.WITHDRAW, centerId, 0, null,
                new JournalItem(UUID.randomUUID(), 0, MusicCenterItemCodec.serialize(centerDisc)));
        when(exchange.beginWithdraw(any(), any(), any(int.class)))
                .thenReturn(new ExchangeResult(ExchangeStatus.OK, operation, null));
        when(exchange.rollbackWithdraw(any(), anyString()))
                .thenReturn(new ExchangeResult(ExchangeStatus.OK, operation, null));
        when(manager.scheduleOnGameThread(any(), anyString(), any())).thenAnswer(invocation -> {
            Runnable task = invocation.getArgument(2);
            task.run();
            return true;
        });
        MusicCenterMenu menu = mock(MusicCenterMenu.class);

        ExchangeResult result = playerExchange.withdrawToSlotReplacing(player, centerId, 0, 1, menu).join();
        assertEquals(ExchangeStatus.REJECTED_CENTER_NOT_READY, result.status());
        verify(inventory, never()).setItem(any(int.class), any());
        verify(player, never()).setItemOnCursor(any());
        verify(exchange).rollbackWithdraw(operation.id(),
                "Music center session or cursor changed before replacement withdrawal");
    }

    @Test
    void movePendingSwap_inactiveMenuSession_rejectedBeforeCommit() {
        UUID centerId = UUID.randomUUID();
        MusicCenterMenu menu = mock(MusicCenterMenu.class);
        UUID pendingJournal = UUID.randomUUID();
        UUID discId = UUID.randomUUID();

        ExchangeResult result = playerExchange.movePendingSwap(player, centerId, 0, 1,
                pendingJournal, discId, menu).join();

        assertEquals(ExchangeStatus.REJECTED_INVALID, result.status());
        verify(exchange, never()).commitReplacementMove(any(), any(), any(int.class));
    }

    @Test
    void withdrawToSlotReplacing_replacedPlayerSession_rollsBackWithoutTouchingNewPlayer() {
        UUID centerId = UUID.randomUUID();
        UUID playerId = UUID.randomUUID();
        Player oldPlayer = mock(Player.class);
        PlayerInventory oldInventory = mock(PlayerInventory.class);
        when(oldPlayer.getUniqueId()).thenReturn(playerId);
        when(oldPlayer.isOnline()).thenReturn(true);
        when(oldPlayer.getInventory()).thenReturn(oldInventory);
        when(oldPlayer.getLocation()).thenReturn(new Location(null, 0, 0, 0));
        ItemStack centerDisc = new ItemStack(Material.MUSIC_DISC_CAT);
        ItemStack replaced = new ItemStack(Material.STONE, 4);
        when(oldInventory.getItem(1)).thenReturn(replaced);
        JournalEntry operation = operation(JournalOperationType.WITHDRAW, centerId, 0, null,
                new JournalItem(UUID.randomUUID(), 0, MusicCenterItemCodec.serialize(centerDisc)));
        when(exchange.beginWithdraw(any(), any(), any(int.class)))
                .thenReturn(new ExchangeResult(ExchangeStatus.OK, operation, null));
        when(exchange.rollbackWithdraw(any(), anyString()))
                .thenReturn(new ExchangeResult(ExchangeStatus.OK, operation, null));
        Player newPlayer = mock(Player.class);
        java.util.concurrent.atomic.AtomicReference<Player> currentPlayer = new java.util.concurrent.atomic.AtomicReference<>(oldPlayer);
        java.util.concurrent.atomic.AtomicReference<Runnable> scheduled = new java.util.concurrent.atomic.AtomicReference<>();
        java.util.concurrent.atomic.AtomicInteger scheduleCalls = new java.util.concurrent.atomic.AtomicInteger();
        when(manager.scheduleOnGameThread(any(), anyString(), any())).thenAnswer(invocation -> {
            Runnable task = invocation.getArgument(2);
            if (scheduleCalls.getAndIncrement() == 0) {
                scheduled.set(task);
            } else {
                task.run();
            }
            return true;
        });
        MusicCenterPlayerExchange exchangeWithRelog =
                new MusicCenterPlayerExchange(manager, exchange, logger, id -> currentPlayer.get());

        CompletableFuture<ExchangeResult> future =
                exchangeWithRelog.withdrawToSlotReplacing(oldPlayer, centerId, 0, 1);
        currentPlayer.set(newPlayer);
        scheduled.get().run();

        ExchangeResult result = future.join();
        assertEquals(ExchangeStatus.REJECTED_NOT_FOUND, result.status());
        verify(oldInventory, never()).setItem(any(int.class), any());
        verify(newPlayer, never()).saveData();
        verify(newPlayer, never()).setItemOnCursor(any());
        verify(exchange).rollbackWithdraw(operation.id(), "Player left before withdrawal");
    }

    private static JournalEntry operation(JournalOperationType type, UUID centerId, Integer sourceSlot,
                                          Integer targetSlot, JournalItem... items) {
        long now = System.currentTimeMillis();
        return new JournalEntry(UUID.randomUUID(), type, JournalState.PREPARED, centerId, null,
                sourceSlot, targetSlot, null, now, now, List.of(items));
    }

    private static Logger quietLogger() {
        Logger logger = Logger.getLogger("musiccenter-player-test-" + UUID.randomUUID());
        logger.setUseParentHandlers(false);
        logger.setLevel(Level.OFF);
        return logger;
    }
}
