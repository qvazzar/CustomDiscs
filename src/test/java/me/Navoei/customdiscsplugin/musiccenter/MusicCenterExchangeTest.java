package me.Navoei.customdiscsplugin.musiccenter;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import java.util.logging.Level;
import java.util.logging.Logger;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

class MusicCenterExchangeTest {

    @TempDir
    Path tempDir;

    private Logger logger;
    private MusicCenterDatabase database;
    private MusicCenterRepository repository;
    private MusicCenterLibrary library;
    private MusicCenterExchangeService exchange;

    @BeforeEach
    void setUp() {
        logger = Logger.getLogger("musiccenter-exchange-test-" + UUID.randomUUID());
        logger.setUseParentHandlers(false);
        logger.setLevel(Level.OFF);
        database = MusicCenterDatabase.open(tempDir.resolve("exchange.db"), logger);
        repository = new MusicCenterRepository(database, logger);
        library = new MusicCenterLibrary(repository, logger);
        exchange = new MusicCenterExchangeService(repository, library, logger);
    }

    @AfterEach
    void tearDown() {
        database.close();
    }

    @Test
    void deposit_prepareAndCommit_addsDiscAndUpdatesLibrary() {
        UUID centerId = newCenter();
        byte[] data = bytes("disc-a");

        ExchangeResult prepared = exchange.prepareDeposit(centerId, UUID.randomUUID(), 3, data);
        assertTrue(prepared.isSuccess());
        assertEquals(JournalState.PREPARED, repository.findJournal(prepared.operation().id()).orElseThrow().state());
        assertTrue(repository.findDiscs(centerId).isEmpty());

        ExchangeResult committed = exchange.commitDeposit(prepared.operation().id());
        assertTrue(committed.isSuccess());
        assertEquals(JournalState.COMMITTED, committed.operation().state());
        assertEquals(1, repository.findDiscs(centerId).size());
        assertArrayEquals(data, repository.findDiscs(centerId).getFirst().itemData());
        CenterSession session = library.findById(centerId).orElseThrow();
        assertTrue(session.isReady());
        assertEquals(1, session.discs().size());
        assertEquals(3, session.discs().getFirst().slot());
    }

    @Test
    void deposit_abortBeforePlayerChange_leavesNoDiscAndNoBlock() {
        UUID centerId = newCenter();
        ExchangeResult prepared = exchange.prepareDeposit(centerId, UUID.randomUUID(), 0, bytes("aborted"));
        assertTrue(prepared.isSuccess());

        ExchangeResult aborted = exchange.abortPreparedDeposit(prepared.operation().id(), "player inventory changed");
        assertEquals(ExchangeStatus.OK, aborted.status());
        assertEquals(JournalState.ABORTED, aborted.operation().state());
        assertTrue(repository.findDiscs(centerId).isEmpty());
        assertTrue(repository.blockedItemIds().isEmpty());
    }

    @Test
    void commitDeposit_conflictBlocksOnlyDisputedItemAndKeepsOtherLibraryAvailable() {
        UUID centerId = newCenter();
        UUID existingDisc = depositAndGetDisc(centerId, bytes("existing"), 5);

        ExchangeResult waiting = exchange.prepareDeposit(centerId, UUID.randomUUID(), 6, bytes("waiting"));
        assertTrue(waiting.isSuccess());
        UUID occupyingDisc = UUID.randomUUID();
        database.inTransaction(connection -> {
            try (var statement = connection.prepareStatement("""
                    INSERT INTO music_discs (id, center_id, slot, item_data, created_at, updated_at)
                    VALUES (?, ?, 6, ?, ?, ?)""")) {
                long now = System.currentTimeMillis();
                statement.setString(1, occupyingDisc.toString());
                statement.setString(2, centerId.toString());
                statement.setBytes(3, bytes("occupying"));
                statement.setLong(4, now);
                statement.setLong(5, now);
                statement.executeUpdate();
            }
        });

        ExchangeResult conflict = exchange.commitDeposit(waiting.operation().id());
        assertEquals(ExchangeStatus.DISPUTED, conflict.status());
        UUID disputedItem = waiting.operation().items().getFirst().itemId();
        assertEquals(Set.of(disputedItem), exchange.blockedItemIds());
        assertTrue(exchange.isBlocked(disputedItem));

        ExchangeResult withdrawExisting = exchange.beginWithdraw(centerId, UUID.randomUUID(), 5);
        assertTrue(withdrawExisting.isSuccess());
        assertEquals(existingDisc, withdrawExisting.operation().items().getFirst().itemId());
    }

    @Test
    void withdraw_beginAndCommit_retiresDiscAndPreventsSecondIssue() {
        UUID centerId = newCenter();
        byte[] data = bytes("withdraw-me");
        UUID discId = depositAndGetDisc(centerId, data, 0);

        ExchangeResult begun = exchange.beginWithdraw(centerId, UUID.randomUUID(), 0);
        assertTrue(begun.isSuccess());
        assertEquals(JournalOperationType.WITHDRAW, begun.operation().operationType());
        assertArrayEquals(data, begun.operation().items().getFirst().itemData());
        assertTrue(library.findById(centerId).orElseThrow().discs().isEmpty());
        assertTrue(exchange.isRetired(discId));
        assertEquals(JournalState.PREPARED, begun.operation().state());

        ExchangeResult committed = exchange.commitWithdraw(begun.operation().id());
        assertTrue(committed.isSuccess());
        assertEquals(JournalState.COMMITTED, committed.operation().state());

        ExchangeResult again = exchange.beginWithdraw(centerId, UUID.randomUUID(), 0);
        assertEquals(ExchangeStatus.REJECTED_NOT_FOUND, again.status());
        assertTrue(exchange.isRetired(discId));
    }

    @Test
    void recoverInterruptedOperations_disputesOnlyTheirItemsAndDoesNotReissue() {
        UUID centerId = newCenter();
        UUID keptDisc = depositAndGetDisc(centerId, bytes("kept"), 1);
        UUID withdrawnDisc = depositAndGetDisc(centerId, bytes("withdrawn"), 0);

        ExchangeResult withdraw = exchange.beginWithdraw(centerId, UUID.randomUUID(), 0);
        assertTrue(withdraw.isSuccess());
        ExchangeResult interruptedDeposit = exchange.prepareDeposit(centerId, UUID.randomUUID(), 10, bytes("incoming"));
        assertTrue(interruptedDeposit.isSuccess());
        UUID incomingItem = interruptedDeposit.operation().items().getFirst().itemId();

        List<JournalEntry> recovered = exchange.recoverInterruptedOperations();

        assertEquals(2, recovered.size());
        assertTrue(recovered.stream().allMatch(entry -> entry.state() == JournalState.DISPUTED));
        assertEquals(Set.of(withdrawnDisc, incomingItem), exchange.blockedItemIds());
        assertTrue(exchange.isRetired(withdrawnDisc));
        assertFalse(repository.findDiscs(centerId).stream().anyMatch(disc -> disc.id().equals(withdrawnDisc)));
        assertEquals(JournalState.DISPUTED,
                repository.findJournal(withdraw.operation().id()).orElseThrow().state());
        assertEquals(JournalState.DISPUTED,
                repository.findJournal(interruptedDeposit.operation().id()).orElseThrow().state());

        ExchangeResult keptWithdraw = exchange.beginWithdraw(centerId, UUID.randomUUID(), 1);
        assertTrue(keptWithdraw.isSuccess());
        assertEquals(keptDisc, keptWithdraw.operation().items().getFirst().itemId());

        ExchangeResult confirmed = exchange.confirmDisputedOperation(interruptedDeposit.operation().id());
        assertTrue(confirmed.isSuccess());
        assertEquals(JournalState.CONFIRMED, confirmed.operation().state());
        assertFalse(exchange.isBlocked(incomingItem));
        assertTrue(exchange.isRetired(withdrawnDisc));
        assertTrue(repository.findDiscs(centerId).stream().noneMatch(disc -> disc.id().equals(withdrawnDisc)));
    }

    @Test
    void beginDestroy_removesCenterWithJournalAndDropsItemsSeparately() {
        CenterPosition position = new CenterPosition(UUID.randomUUID(), 4, 70, -8);
        UUID centerId = library.createNewCenter(position).center().id();
        UUID alpha = depositAndGetDisc(centerId, bytes("alpha"), 2);
        UUID beta = depositAndGetDisc(centerId, bytes("beta"), 7);

        ExchangeResult prepared = exchange.beginDestroy(position, UUID.randomUUID());
        assertTrue(prepared.isSuccess());
        JournalEntry operation = prepared.operation();
        assertEquals(JournalOperationType.DESTROY, operation.operationType());
        assertEquals(JournalState.PREPARED, operation.state());
        assertEquals(2, operation.items().size());
        assertEquals(alpha, operation.items().get(0).itemId());
        assertEquals(beta, operation.items().get(1).itemId());
        assertTrue(repository.findCenterById(centerId).isEmpty());
        assertTrue(repository.findDiscs(centerId).isEmpty());
        assertTrue(exchange.isRetired(alpha));
        assertTrue(exchange.isRetired(beta));
        assertTrue(library.findByPosition(position).isEmpty());

        ExchangeResult completed = exchange.completeDestroy(operation.id());
        assertTrue(completed.isSuccess());
        assertEquals(JournalState.COMMITTED, completed.operation().state());
        assertEquals(ExchangeStatus.REJECTED_NOT_FOUND,
                exchange.beginDestroy(position, UUID.randomUUID()).status());
        assertTrue(exchange.blockedItemIds().isEmpty());
    }

    @Test
    void destroy_failureKeepsJournalForRecoveryAndNewCenterStaysEmpty() {
        CenterPosition position = new CenterPosition(UUID.randomUUID(), 1, 64, 1);
        UUID oldCenter = library.createNewCenter(position).center().id();
        UUID oldDisc = depositAndGetDisc(oldCenter, bytes("old"), 0);

        ExchangeResult prepared = exchange.beginDestroy(position, null);
        assertTrue(prepared.isSuccess());
        ExchangeResult disputed = exchange.disputeOperation(prepared.operation().id(), "drop failed");
        assertEquals(ExchangeStatus.DISPUTED, disputed.status());
        assertEquals(Set.of(oldDisc), exchange.blockedItemIds());

        CenterSession replacement = library.createNewCenter(position);
        assertTrue(replacement.isReady());
        assertTrue(replacement.discs().isEmpty());
        assertNotEquals(oldCenter, replacement.center().id());
        assertEquals(1, repository.findJournalItems(prepared.operation().id()).size());
    }


    @Test
    void prepareDeposit_sameSlotRace_rejectsSecondPlayerUntilAbortOrCommit() {
        UUID centerId = newCenter();
        UUID playerA = UUID.randomUUID();
        UUID playerB = UUID.randomUUID();

        ExchangeResult first = exchange.prepareDeposit(centerId, playerA, 0, bytes("a"));
        assertTrue(first.isSuccess());
        ExchangeResult second = exchange.prepareDeposit(centerId, playerB, 0, bytes("b"));
        assertEquals(ExchangeStatus.REJECTED_SLOT_OCCUPIED, second.status());
        assertTrue(repository.findDiscs(centerId).isEmpty());

        ExchangeResult aborted = exchange.abortPreparedDeposit(first.operation().id(), "test abort");
        assertTrue(aborted.isSuccess());
        ExchangeResult afterAbort = exchange.prepareDeposit(centerId, playerB, 0, bytes("b"));
        assertTrue(afterAbort.isSuccess());
        ExchangeResult committed = exchange.commitDeposit(afterAbort.operation().id());
        assertTrue(committed.isSuccess());
        assertEquals(1, repository.findDiscs(centerId).size());

        ExchangeResult afterCommit = exchange.prepareDeposit(centerId, playerA, 0, bytes("c"));
        assertEquals(ExchangeStatus.REJECTED_SLOT_OCCUPIED, afterCommit.status());
    }

    @Test
    void prepareWithdraw_reservesSlotUntilCommitOrRollback() {
        UUID centerId = newCenter();
        UUID discId = depositAndGetDisc(centerId, bytes("withdraw"), 0);

        ExchangeResult firstWithdraw = exchange.beginWithdraw(centerId, UUID.randomUUID(), 0);
        assertTrue(firstWithdraw.isSuccess());
        assertTrue(repository.findDiscAt(centerId, 0).isEmpty());
        assertEquals(ExchangeStatus.REJECTED_SLOT_OCCUPIED,
                exchange.prepareDeposit(centerId, UUID.randomUUID(), 0, bytes("blocked")).status());

        ExchangeResult rolledBack = exchange.rollbackWithdraw(firstWithdraw.operation().id(), "cancel");
        assertTrue(rolledBack.isSuccess());
        assertEquals(discId, repository.findDiscAt(centerId, 0).orElseThrow().id());
        assertEquals(ExchangeStatus.REJECTED_SLOT_OCCUPIED,
                exchange.prepareDeposit(centerId, UUID.randomUUID(), 0, bytes("blocked-2")).status());

        ExchangeResult secondWithdraw = exchange.beginWithdraw(centerId, UUID.randomUUID(), 0);
        assertTrue(secondWithdraw.isSuccess());
        assertEquals(ExchangeStatus.REJECTED_SLOT_OCCUPIED,
                exchange.prepareDeposit(centerId, UUID.randomUUID(), 0, bytes("blocked-3")).status());
        assertTrue(exchange.commitWithdraw(secondWithdraw.operation().id()).isSuccess());
        ExchangeResult afterCommit = exchange.prepareDeposit(centerId, UUID.randomUUID(), 0, bytes("free"));
        assertTrue(afterCommit.isSuccess());
        assertTrue(exchange.abortPreparedDeposit(afterCommit.operation().id(), "done").isSuccess());
    }

    @Test
    void commitDeposit_foreignPreparedReservation_disputesWithoutInsertingAnotherDisc() {
        UUID centerId = newCenter();
        ExchangeResult prepared = exchange.prepareDeposit(centerId, UUID.randomUUID(), 0, bytes("mine"));
        assertTrue(prepared.isSuccess());
        database.inTransaction(connection -> {
            UUID foreignJournal = UUID.randomUUID();
            long now = System.currentTimeMillis();
            try (var journal = connection.prepareStatement("""
                    INSERT INTO exchange_journal (
                        id, operation_type, state, center_id, player_id, source_slot, target_slot,
                        error, created_at, updated_at
                    ) VALUES (?, 'DEPOSIT', 'PREPARED', ?, ?, NULL, 0, NULL, ?, ?)""")) {
                journal.setString(1, foreignJournal.toString());
                journal.setString(2, centerId.toString());
                journal.setString(3, UUID.randomUUID().toString());
                journal.setLong(4, now);
                journal.setLong(5, now);
                journal.executeUpdate();
            }
        });

        ExchangeResult conflict = exchange.commitDeposit(prepared.operation().id());
        assertEquals(ExchangeStatus.DISPUTED, conflict.status());
        assertTrue(repository.findDiscs(centerId).isEmpty());
        assertTrue(exchange.blockedItemIds().contains(
                prepared.operation().items().getFirst().itemId()));
    }

    @Test
    void completeWithdrawOrDestroy_wrongJournalType_keepsDepositPrepared() {
        UUID centerId = newCenter();
        ExchangeResult prepared = exchange.prepareDeposit(centerId, UUID.randomUUID(), 0, bytes("deposit"));
        assertTrue(prepared.isSuccess());
        UUID journalId = prepared.operation().id();

        ExchangeResult wrongWithdraw = exchange.commitWithdraw(journalId);
        assertEquals(ExchangeStatus.REJECTED_INVALID, wrongWithdraw.status());
        JournalEntry afterWithdrawCall = repository.findJournal(journalId).orElseThrow();
        assertEquals(JournalState.PREPARED, afterWithdrawCall.state());
        assertEquals(JournalOperationType.DEPOSIT, afterWithdrawCall.operationType());

        ExchangeResult wrongDestroy = exchange.completeDestroy(journalId);
        assertEquals(ExchangeStatus.REJECTED_INVALID, wrongDestroy.status());
        JournalEntry afterDestroyCall = repository.findJournal(journalId).orElseThrow();
        assertEquals(JournalState.PREPARED, afterDestroyCall.state());
        assertEquals(JournalOperationType.DEPOSIT, afterDestroyCall.operationType());

        ExchangeResult committed = exchange.commitDeposit(journalId);
        assertTrue(committed.isSuccess());
        assertEquals(JournalState.COMMITTED, committed.operation().state());

        ExchangeResult lateWrongWithdraw = exchange.commitWithdraw(journalId);
        assertEquals(ExchangeStatus.REJECTED_INVALID, lateWrongWithdraw.status());
        assertEquals(JournalState.COMMITTED, repository.findJournal(journalId).orElseThrow().state());
    }

    @Test
    void rollbackWithdraw_restoresDiscAndAllowsRepeatedWithdrawal() {
        UUID centerId = newCenter();
        UUID keptDisc = depositAndGetDisc(centerId, bytes("kept"), 1);
        UUID discId = depositAndGetDisc(centerId, bytes("withdraw"), 0);

        ExchangeResult begun = exchange.beginWithdraw(centerId, UUID.randomUUID(), 0);
        assertTrue(begun.isSuccess());
        assertTrue(exchange.isRetired(discId));
        assertTrue(repository.findDiscAt(centerId, 0).isEmpty());

        ExchangeResult rolledBack = exchange.rollbackWithdraw(begun.operation().id(), "player inventory full");
        assertEquals(ExchangeStatus.OK, rolledBack.status());
        assertEquals(JournalState.ABORTED, rolledBack.operation().state());
        assertEquals(discId, repository.findDiscAt(centerId, 0).orElseThrow().id());
        assertFalse(exchange.isRetired(discId));
        assertTrue(exchange.blockedItemIds().isEmpty());
        assertEquals(keptDisc, repository.findDiscAt(centerId, 1).orElseThrow().id());
        assertEquals(2, library.findById(centerId).orElseThrow().discs().size());

        ExchangeResult second = exchange.beginWithdraw(centerId, UUID.randomUUID(), 0);
        assertTrue(second.isSuccess());
        assertEquals(discId, second.operation().items().getFirst().itemId());
    }

    @Test
    void rollbackWithdraw_destroyedCenter_keepsDisputedDataAndDoesNotReissue() {
        CenterPosition position = new CenterPosition(UUID.randomUUID(), 2, 64, 2);
        UUID centerId = library.createNewCenter(position).center().id();
        UUID keptDisc = depositAndGetDisc(centerId, bytes("kept"), 1);
        UUID discId = depositAndGetDisc(centerId, bytes("withdraw"), 0);

        ExchangeResult begun = exchange.beginWithdraw(centerId, UUID.randomUUID(), 0);
        assertTrue(begun.isSuccess());
        ExchangeResult destroyed = exchange.beginDestroy(position, UUID.randomUUID());
        assertTrue(destroyed.isSuccess());
        assertEquals(1, destroyed.operation().items().size());
        assertEquals(keptDisc, destroyed.operation().items().getFirst().itemId());
        assertTrue(exchange.completeDestroy(destroyed.operation().id()).isSuccess());

        ExchangeResult rollback = exchange.rollbackWithdraw(begun.operation().id(), "player left");
        assertEquals(ExchangeStatus.DISPUTED, rollback.status());
        assertEquals(JournalState.DISPUTED,
                repository.findJournal(begun.operation().id()).orElseThrow().state());
        assertTrue(exchange.blockedItemIds().contains(discId));
        assertTrue(exchange.isRetired(discId));
        assertTrue(repository.findCenterById(centerId).isEmpty());

        ExchangeResult confirmed = exchange.confirmDisputedOperation(begun.operation().id());
        assertTrue(confirmed.isSuccess());
        assertTrue(repository.findCenterById(centerId).isEmpty());
        assertTrue(repository.findDiscs(centerId).isEmpty());
        assertTrue(exchange.isRetired(discId));
    }

    @Test
    void rollbackWithdraw_wrongType_doesNotChangePreparedDeposit() {
        UUID centerId = newCenter();
        ExchangeResult prepared = exchange.prepareDeposit(centerId, UUID.randomUUID(), 0, bytes("deposit"));
        assertTrue(prepared.isSuccess());
        UUID journalId = prepared.operation().id();

        ExchangeResult rollback = exchange.rollbackWithdraw(journalId, "wrong type");
        assertEquals(ExchangeStatus.REJECTED_INVALID, rollback.status());
        JournalEntry journal = repository.findJournal(journalId).orElseThrow();
        assertEquals(JournalState.PREPARED, journal.state());
        assertEquals(JournalOperationType.DEPOSIT, journal.operationType());
        assertTrue(exchange.commitDeposit(journalId).isSuccess());
    }

    @Test
    void replacementDeposit_abortKeepsOriginalAndMoveCommitsBothDiscs() {
        UUID centerId = newCenter();
        byte[] original = bytes("original");
        byte[] incoming = bytes("incoming");
        UUID originalId = depositAndGetDisc(centerId, original, 0);

        ExchangeResult prepared = exchange.prepareReplacementDeposit(centerId, UUID.randomUUID(), 0,
                incoming, originalId);
        assertTrue(prepared.isSuccess(), prepared.message());
        JournalEntry pending = prepared.operation();
        assertEquals(JournalState.PREPARED, pending.state());
        assertEquals(1, repository.findDiscs(centerId).size());
        assertArrayEquals(original, repository.findDiscAt(centerId, 0).orElseThrow().itemData());

        ExchangeResult aborted = exchange.abortPreparedDeposit(pending.id(), "cancel");
        assertTrue(aborted.isSuccess());
        assertEquals(JournalState.ABORTED, aborted.operation().state());
        assertEquals(originalId, repository.findDiscAt(centerId, 0).orElseThrow().id());

        ExchangeResult second = exchange.prepareReplacementDeposit(centerId, UUID.randomUUID(), 0,
                incoming, originalId);
        assertTrue(second.isSuccess(), second.message());
        UUID incomingId = second.operation().items().getFirst().itemId();
        ExchangeResult moved = exchange.commitReplacementMove(second.operation().id(), originalId, 1);
        assertTrue(moved.isSuccess(), moved.message());
        assertEquals(JournalState.COMMITTED, moved.operation().state());
        assertEquals(originalId, repository.findDiscAt(centerId, 1).orElseThrow().id());
        assertArrayEquals(original, repository.findDiscAt(centerId, 1).orElseThrow().itemData());
        assertEquals(incomingId, repository.findDiscAt(centerId, 0).orElseThrow().id());
        assertArrayEquals(incoming, repository.findDiscAt(centerId, 0).orElseThrow().itemData());
        assertEquals(2, library.findById(centerId).orElseThrow().discs().size());
    }

    @Test
    void replacementExtraction_endAndRollbackKeepSingleCopy() {
        UUID centerId = newCenter();
        byte[] original = bytes("original");
        byte[] incoming = bytes("incoming");
        UUID originalId = depositAndGetDisc(centerId, original, 0);

        ExchangeResult prepared = exchange.prepareReplacementDeposit(centerId, UUID.randomUUID(), 0,
                incoming, originalId);
        assertTrue(prepared.isSuccess(), prepared.message());
        ExchangeResult begun = exchange.beginReplacementWithdraw(prepared.operation().id(),
                UUID.randomUUID(), originalId);
        assertTrue(begun.isSuccess(), begun.message());
        assertEquals(JournalOperationType.WITHDRAW, begun.operation().operationType());
        assertTrue(repository.findDiscAt(centerId, 0).isEmpty());
        assertTrue(exchange.isRetired(originalId));
        assertEquals(JournalState.PREPARED,
                repository.findJournal(prepared.operation().id()).orElseThrow().state());

        ExchangeResult rolledBack = exchange.rollbackReplacementWithdraw(begun.operation().id(), "cancel");
        assertTrue(rolledBack.isSuccess(), rolledBack.message());
        assertEquals(JournalState.ABORTED, rolledBack.operation().state());
        assertEquals(originalId, repository.findDiscAt(centerId, 0).orElseThrow().id());
        assertFalse(exchange.isRetired(originalId));
        assertEquals(JournalState.PREPARED,
                repository.findJournal(prepared.operation().id()).orElseThrow().state());

        ExchangeResult begunAgain = exchange.beginReplacementWithdraw(prepared.operation().id(),
                UUID.randomUUID(), originalId);
        assertTrue(begunAgain.isSuccess(), begunAgain.message());
        ExchangeResult committed = exchange.completeReplacementExtraction(prepared.operation().id(),
                begunAgain.operation().id());
        assertTrue(committed.isSuccess(), committed.message());
        assertEquals(JournalState.COMMITTED, committed.operation().state());
        assertEquals(JournalState.COMMITTED,
                repository.findJournal(begunAgain.operation().id()).orElseThrow().state());
        assertTrue(repository.findDiscAt(centerId, 0).isPresent());
        assertNotEquals(originalId, repository.findDiscAt(centerId, 0).orElseThrow().id());
        assertArrayEquals(incoming, repository.findDiscAt(centerId, 0).orElseThrow().itemData());
        assertTrue(exchange.isRetired(originalId));
        assertEquals(1, repository.findDiscs(centerId).size());
    }

    @Test
    void replacementInterrupted_disputesIncomingAndKeepsOriginalDisc() {
        UUID centerId = newCenter();
        UUID originalId = depositAndGetDisc(centerId, bytes("original"), 0);
        ExchangeResult prepared = exchange.prepareReplacementDeposit(centerId, UUID.randomUUID(), 0,
                bytes("incoming"), originalId);
        assertTrue(prepared.isSuccess());
        UUID incomingId = prepared.operation().items().getFirst().itemId();

        List<JournalEntry> recovered = exchange.recoverInterruptedOperations();

        assertEquals(1, recovered.size());
        assertEquals(JournalState.DISPUTED, recovered.getFirst().state());
        assertTrue(exchange.blockedItemIds().contains(incomingId));
        assertFalse(exchange.isBlocked(originalId));
        assertEquals(originalId, repository.findDiscAt(centerId, 0).orElseThrow().id());
        ExchangeResult confirmed = exchange.confirmDisputedOperation(prepared.operation().id());
        assertTrue(confirmed.isSuccess());
        assertFalse(exchange.isBlocked(incomingId));
        assertEquals(1, repository.findDiscs(centerId).size());
    }

    @Test
    void exchange_commitAndRollbackAreJournaledAndRecoverWithoutReissue() {
        UUID centerId = newCenter();
        byte[] original = bytes("original");
        byte[] incoming = bytes("incoming");
        UUID originalId = depositAndGetDisc(centerId, original, 0);

        ExchangeResult prepared = exchange.prepareExchange(centerId, UUID.randomUUID(), 0, incoming, originalId);
        assertTrue(prepared.isSuccess(), prepared.message());
        UUID incomingId = prepared.operation().items().stream()
                .map(JournalItem::itemId)
                .filter(id -> !id.equals(originalId))
                .findFirst()
                .orElseThrow();
        assertTrue(repository.findDiscAt(centerId, 0).isEmpty());
        assertTrue(exchange.isRetired(originalId));
        ExchangeResult committed = exchange.commitExchange(prepared.operation().id(), originalId);
        assertTrue(committed.isSuccess(), committed.message());
        assertEquals(incomingId, repository.findDiscAt(centerId, 0).orElseThrow().id());
        assertArrayEquals(incoming, repository.findDiscAt(centerId, 0).orElseThrow().itemData());

        UUID rollbackCenter = newCenter();
        UUID outgoingId = depositAndGetDisc(rollbackCenter, bytes("outgoing"), 2);
        ExchangeResult rollbackPrepared = exchange.prepareExchange(rollbackCenter, UUID.randomUUID(), 2,
                bytes("replacement"), outgoingId);
        assertTrue(rollbackPrepared.isSuccess(), rollbackPrepared.message());
        ExchangeResult rolledBack = exchange.rollbackExchange(rollbackPrepared.operation().id(),
                outgoingId, "cancelled");
        assertTrue(rolledBack.isSuccess(), rolledBack.message());
        assertEquals(JournalState.ABORTED, rolledBack.operation().state());
        assertEquals(outgoingId, repository.findDiscAt(rollbackCenter, 2).orElseThrow().id());
        assertFalse(exchange.isRetired(outgoingId));

        UUID recoveryCenter = newCenter();
        UUID recoveryOutgoing = depositAndGetDisc(recoveryCenter, bytes("recover-out"), 1);
        ExchangeResult interrupted = exchange.prepareExchange(recoveryCenter, UUID.randomUUID(), 1,
                bytes("recover-in"), recoveryOutgoing);
        assertTrue(interrupted.isSuccess());
        UUID interruptedIncoming = interrupted.operation().items().stream()
                .map(JournalItem::itemId)
                .filter(id -> !id.equals(recoveryOutgoing))
                .findFirst()
                .orElseThrow();
        List<JournalEntry> recovered = exchange.recoverInterruptedOperations();
        assertEquals(1, recovered.size());
        assertEquals(JournalState.DISPUTED, recovered.getFirst().state());
        assertTrue(exchange.blockedItemIds().containsAll(Set.of(recoveryOutgoing, interruptedIncoming)));
        assertTrue(exchange.isRetired(recoveryOutgoing));
        assertTrue(repository.findDiscAt(recoveryCenter, 1).isEmpty());
        ExchangeResult confirmed = exchange.confirmDisputedOperation(interrupted.operation().id());
        assertTrue(confirmed.isSuccess());
        assertTrue(exchange.isRetired(recoveryOutgoing));
        assertTrue(repository.findDiscAt(recoveryCenter, 1).isEmpty());
    }

    private UUID newCenter() {
        return library.load(new CenterPosition(UUID.randomUUID(), 0, 64, 0)).center().id();
    }

    private UUID depositAndGetDisc(UUID centerId, byte[] data, int slot) {
        ExchangeResult prepared = exchange.prepareDeposit(centerId, UUID.randomUUID(), slot, data);
        assertTrue(prepared.isSuccess(), prepared.message());
        ExchangeResult committed = exchange.commitDeposit(prepared.operation().id());
        assertTrue(committed.isSuccess(), committed.message());
        return prepared.operation().items().getFirst().itemId();
    }

    private static byte[] bytes(String value) {
        return value.getBytes(StandardCharsets.UTF_8);
    }
}
