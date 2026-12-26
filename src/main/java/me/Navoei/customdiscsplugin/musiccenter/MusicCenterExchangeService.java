package me.Navoei.customdiscsplugin.musiccenter;

import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.function.Consumer;
import java.util.logging.Level;
import java.util.logging.Logger;

/**
 * Confirmed item exchange protocol between a player inventory and a music center.
 * <p>
 * Protocol guarantees:
 * <ul>
 *     <li>a journal record is committed to SQLite before any player inventory mutation;</li>
 *     <li>the player inventory data must be saved to disk before the SQLite step that confirms the operation, so a
 *     server crash cannot leave both the player item and the library disc present;</li>
 *     <li>withdrawal removes and permanently retires the disc in SQLite before the item is given to the player;</li>
 *     <li>any failure after preparation marks only that operation and its item ids as blocked;</li>
 *     <li>an interrupted prepared operation is never completed automatically on restart;</li>
 *     <li>admin confirmation releases the operation block but never reissues a retired item id.</li>
 * </ul>
 * Recovery of a crash between saving the player inventory and SQLite: a prepared journal entry survives and is
 * changed to {@link JournalState#DISPUTED} on the next startup; its item ids are added to the blocked list, so other
 * library items stay available and the disputed item is never issued again. An administrator compares the player
 * data on disk with the snapshots kept in the journal before confirming the operation.
 * <p>
 * The adapter must call {@link #commitDeposit(UUID)} or {@link #commitWithdraw(UUID)} after saving the player
 * inventory and {@link #disputeOperation(UUID, String)} when that change or its save cannot be confirmed.
 */
public final class MusicCenterExchangeService {

    private final MusicCenterRepository repository;
    private final MusicCenterLibrary library;
    private final Logger logger;
    private final Consumer<UUID> libraryChangeListener;

    public MusicCenterExchangeService(MusicCenterRepository repository, MusicCenterLibrary library, Logger logger) {
        this(repository, library, logger, centerId -> {
        });
    }

    public MusicCenterExchangeService(MusicCenterRepository repository, MusicCenterLibrary library, Logger logger,
                                      Consumer<UUID> libraryChangeListener) {
        this.repository = Objects.requireNonNull(repository, "repository");
        this.library = Objects.requireNonNull(library, "library");
        this.logger = Objects.requireNonNull(logger, "logger");
        this.libraryChangeListener = Objects.requireNonNull(libraryChangeListener, "libraryChangeListener");
    }

    public ExchangeResult prepareDeposit(UUID centerId, UUID playerId, int slot, byte[] itemData) {
        if (!library.isMutable(centerId)) {
            return new ExchangeResult(ExchangeStatus.REJECTED_CENTER_NOT_READY, null,
                    "Music center is not ready: " + centerId);
        }
        UUID newItemId = UUID.randomUUID();
        try {
            JournalEntry operation = repository.prepareDeposit(centerId, playerId, slot, itemData, newItemId);
            return new ExchangeResult(ExchangeStatus.OK, operation, null);
        } catch (ExchangeRejectedException e) {
            return new ExchangeResult(e.status(), null, e.getMessage());
        } catch (RuntimeException e) {
            logger.log(Level.SEVERE, "Failed to prepare deposit center=" + centerId
                    + " player=" + playerId + " slot=" + slot, e);
            return new ExchangeResult(ExchangeStatus.FAILED, null, e.getMessage());
        }
    }

    public ExchangeResult commitDeposit(UUID journalId) {
        Objects.requireNonNull(journalId, "journalId");
        try {
            JournalEntry committed = repository.completeDeposit(journalId);
            library.refresh(committed.centerId());
            notifyLibraryChanged(committed.centerId());
            return new ExchangeResult(ExchangeStatus.OK, committed, null);
        } catch (ExchangeRejectedException e) {
            Optional<JournalEntry> existing = repository.findJournal(journalId);
            if (existing.isPresent() && existing.get().state() == JournalState.COMMITTED) {
                return new ExchangeResult(ExchangeStatus.OK, existing.get(), null);
            }
            return disputeAfterFailure(journalId, "Deposit confirmation failed: " + e.getMessage());
        } catch (RuntimeException e) {
            logger.log(Level.SEVERE, "Failed to commit deposit journal=" + journalId, e);
            return disputeAfterFailure(journalId, "Deposit storage failure: " + e.getMessage());
        }
    }

    public ExchangeResult abortPreparedDeposit(UUID journalId, String reason) {
        Objects.requireNonNull(journalId, "journalId");
        try {
            JournalEntry aborted = repository.abortPreparedDeposit(journalId, reason);
            return new ExchangeResult(ExchangeStatus.OK, aborted, null);
        } catch (ExchangeRejectedException e) {
            return new ExchangeResult(e.status(), null, e.getMessage());
        } catch (RuntimeException e) {
            logger.log(Level.SEVERE, "Failed to abort prepared deposit journal=" + journalId, e);
            return new ExchangeResult(ExchangeStatus.FAILED, null, e.getMessage());
        }
    }

    public ExchangeResult moveDisc(UUID centerId, long expectedVersion, int sourceSlot, int targetSlot) {
        Objects.requireNonNull(centerId, "centerId");
        if (!library.isMutable(centerId)) {
            return new ExchangeResult(ExchangeStatus.REJECTED_CENTER_NOT_READY, null,
                    "Music center is not ready: " + centerId);
        }
        try {
            repository.moveDisc(centerId, expectedVersion, sourceSlot, targetSlot);
            library.refresh(centerId);
            notifyLibraryChanged(centerId);
            return new ExchangeResult(ExchangeStatus.OK, null, null);
        } catch (StaleStateException e) {
            return new ExchangeResult(ExchangeStatus.REJECTED_STALE, null, e.getMessage());
        } catch (ExchangeRejectedException e) {
            return new ExchangeResult(e.status(), null, e.getMessage());
        } catch (RuntimeException e) {
            logger.log(Level.SEVERE, "Failed to move music center disc center=" + centerId
                    + " source=" + sourceSlot + " target=" + targetSlot, e);
            return new ExchangeResult(ExchangeStatus.FAILED, null, e.getMessage());
        }
    }

    public ExchangeResult prepareReplacementDeposit(UUID centerId, UUID playerId, int slot, byte[] itemData,
                                                    UUID expectedExistingId) {
        Objects.requireNonNull(centerId, "centerId");
        Objects.requireNonNull(playerId, "playerId");
        Objects.requireNonNull(itemData, "itemData");
        Objects.requireNonNull(expectedExistingId, "expectedExistingId");
        if (!library.isMutable(centerId)) {
            return new ExchangeResult(ExchangeStatus.REJECTED_CENTER_NOT_READY, null,
                    "Music center is not ready: " + centerId);
        }
        UUID newItemId = UUID.randomUUID();
        try {
            JournalEntry operation = repository.prepareReplacementDeposit(centerId, playerId, slot, itemData,
                    newItemId, expectedExistingId);
            return new ExchangeResult(ExchangeStatus.OK, operation, null);
        } catch (ExchangeRejectedException e) {
            return new ExchangeResult(e.status(), null, e.getMessage());
        } catch (RuntimeException e) {
            logger.log(Level.SEVERE, "Failed to prepare replacement deposit center=" + centerId
                    + " player=" + playerId + " slot=" + slot, e);
            return new ExchangeResult(ExchangeStatus.FAILED, null, e.getMessage());
        }
    }

    public ExchangeResult commitReplacementMove(UUID journalId, UUID expectedExistingId, int targetSlot) {
        Objects.requireNonNull(journalId, "journalId");
        Objects.requireNonNull(expectedExistingId, "expectedExistingId");
        try {
            JournalEntry committed = repository.commitReplacementMove(journalId, expectedExistingId, targetSlot);
            library.refresh(committed.centerId());
            notifyLibraryChanged(committed.centerId());
            return new ExchangeResult(ExchangeStatus.OK, committed, null);
        } catch (ExchangeRejectedException e) {
            return new ExchangeResult(e.status(), null, e.getMessage());
        } catch (RuntimeException e) {
            logger.log(Level.SEVERE, "Failed to commit replacement move journal=" + journalId, e);
            return disputeAfterFailure(journalId, "Replacement move storage failure: " + e.getMessage());
        }
    }

    public ExchangeResult beginReplacementWithdraw(UUID pendingDepositJournalId, UUID playerId,
                                                   UUID expectedExistingId) {
        Objects.requireNonNull(pendingDepositJournalId, "pendingDepositJournalId");
        Objects.requireNonNull(playerId, "playerId");
        Objects.requireNonNull(expectedExistingId, "expectedExistingId");
        try {
            JournalEntry operation = repository.beginReplacementWithdraw(pendingDepositJournalId, playerId,
                    expectedExistingId);
            library.refresh(operation.centerId());
            notifyLibraryChanged(operation.centerId());
            return new ExchangeResult(ExchangeStatus.OK, operation, null);
        } catch (ExchangeRejectedException e) {
            return new ExchangeResult(e.status(), null, e.getMessage());
        } catch (RuntimeException e) {
            logger.log(Level.SEVERE, "Failed to begin replacement withdrawal pending="
                    + pendingDepositJournalId, e);
            return new ExchangeResult(ExchangeStatus.FAILED, null, e.getMessage());
        }
    }

    public ExchangeResult rollbackReplacementWithdraw(UUID withdrawJournalId, String reason) {
        Objects.requireNonNull(withdrawJournalId, "withdrawJournalId");
        try {
            JournalEntry rolledBack = repository.rollbackReplacementWithdraw(withdrawJournalId, reason);
            library.refresh(rolledBack.centerId());
            notifyLibraryChanged(rolledBack.centerId());
            return new ExchangeResult(ExchangeStatus.OK, rolledBack, null);
        } catch (ExchangeRejectedException e) {
            return disputeAfterFailure(withdrawJournalId, "Replacement withdrawal rollback failed: "
                    + e.getMessage());
        } catch (RuntimeException e) {
            logger.log(Level.SEVERE, "Failed to roll back replacement withdrawal journal="
                    + withdrawJournalId, e);
            return disputeAfterFailure(withdrawJournalId,
                    "Replacement withdrawal rollback storage failure: " + e.getMessage());
        }
    }

    public ExchangeResult completeReplacementExtraction(UUID pendingDepositJournalId, UUID withdrawJournalId) {
        Objects.requireNonNull(pendingDepositJournalId, "pendingDepositJournalId");
        Objects.requireNonNull(withdrawJournalId, "withdrawJournalId");
        try {
            JournalEntry committed = repository.completeReplacementExtraction(pendingDepositJournalId,
                    withdrawJournalId);
            library.refresh(committed.centerId());
            notifyLibraryChanged(committed.centerId());
            return new ExchangeResult(ExchangeStatus.OK, committed, null);
        } catch (ExchangeRejectedException e) {
            return new ExchangeResult(e.status(), null, e.getMessage());
        } catch (RuntimeException e) {
            logger.log(Level.SEVERE, "Failed to complete replacement extraction pending="
                    + pendingDepositJournalId + " withdraw=" + withdrawJournalId, e);
            disputeOperation(pendingDepositJournalId, "Replacement extraction storage failure");
            return disputeOperation(withdrawJournalId, "Replacement extraction storage failure");
        }
    }

    public ExchangeResult prepareExchange(UUID centerId, UUID playerId, int slot, byte[] incomingData,
                                          UUID expectedOutgoingId) {
        Objects.requireNonNull(centerId, "centerId");
        Objects.requireNonNull(playerId, "playerId");
        Objects.requireNonNull(incomingData, "incomingData");
        Objects.requireNonNull(expectedOutgoingId, "expectedOutgoingId");
        if (!library.isMutable(centerId)) {
            return new ExchangeResult(ExchangeStatus.REJECTED_CENTER_NOT_READY, null,
                    "Music center is not ready: " + centerId);
        }
        UUID incomingItemId = UUID.randomUUID();
        try {
            JournalEntry operation = repository.prepareExchange(centerId, playerId, slot, incomingData,
                    incomingItemId, expectedOutgoingId);
            library.refresh(centerId);
            notifyLibraryChanged(centerId);
            return new ExchangeResult(ExchangeStatus.OK, operation, null);
        } catch (ExchangeRejectedException e) {
            return new ExchangeResult(e.status(), null, e.getMessage());
        } catch (RuntimeException e) {
            logger.log(Level.SEVERE, "Failed to prepare exchange center=" + centerId
                    + " player=" + playerId + " slot=" + slot, e);
            return new ExchangeResult(ExchangeStatus.FAILED, null, e.getMessage());
        }
    }

    public ExchangeResult commitExchange(UUID journalId, UUID outgoingId) {
        Objects.requireNonNull(journalId, "journalId");
        Objects.requireNonNull(outgoingId, "outgoingId");
        try {
            JournalEntry committed = repository.completeExchange(journalId, outgoingId);
            library.refresh(committed.centerId());
            notifyLibraryChanged(committed.centerId());
            return new ExchangeResult(ExchangeStatus.OK, committed, null);
        } catch (ExchangeRejectedException e) {
            return new ExchangeResult(e.status(), null, e.getMessage());
        } catch (RuntimeException e) {
            logger.log(Level.SEVERE, "Failed to commit exchange journal=" + journalId, e);
            return disputeAfterFailure(journalId, "Exchange storage failure: " + e.getMessage());
        }
    }

    public ExchangeResult rollbackExchange(UUID journalId, UUID outgoingId, String reason) {
        Objects.requireNonNull(journalId, "journalId");
        Objects.requireNonNull(outgoingId, "outgoingId");
        try {
            JournalEntry rolledBack = repository.rollbackExchange(journalId, outgoingId, reason);
            library.refresh(rolledBack.centerId());
            notifyLibraryChanged(rolledBack.centerId());
            return new ExchangeResult(ExchangeStatus.OK, rolledBack, null);
        } catch (ExchangeRejectedException e) {
            return disputeAfterFailure(journalId, "Exchange rollback failed: " + e.getMessage());
        } catch (RuntimeException e) {
            logger.log(Level.SEVERE, "Failed to roll back exchange journal=" + journalId, e);
            return disputeAfterFailure(journalId, "Exchange rollback storage failure: " + e.getMessage());
        }
    }

    public ExchangeResult beginWithdraw(UUID centerId, UUID playerId, int slot) {
        if (!library.isMutable(centerId)) {
            return new ExchangeResult(ExchangeStatus.REJECTED_CENTER_NOT_READY, null,
                    "Music center is not ready: " + centerId);
        }
        try {
            JournalEntry operation = repository.prepareWithdraw(centerId, playerId, slot);
            library.refresh(centerId);
            notifyLibraryChanged(centerId);
            return new ExchangeResult(ExchangeStatus.OK, operation, null);
        } catch (ExchangeRejectedException e) {
            return new ExchangeResult(e.status(), null, e.getMessage());
        } catch (RuntimeException e) {
            logger.log(Level.SEVERE, "Failed to begin withdrawal center=" + centerId
                    + " player=" + playerId + " slot=" + slot, e);
            return new ExchangeResult(ExchangeStatus.FAILED, null, e.getMessage());
        }
    }

    public ExchangeResult commitWithdraw(UUID journalId) {
        return completeExpectedType(journalId, JournalOperationType.WITHDRAW, "Withdrawal");
    }

    public ExchangeResult rollbackWithdraw(UUID journalId, String reason) {
        Objects.requireNonNull(journalId, "journalId");
        Optional<JournalEntry> existing = repository.findJournal(journalId);
        if (existing.isEmpty()) {
            return new ExchangeResult(ExchangeStatus.REJECTED_NOT_FOUND, null,
                    "Journal not found: " + journalId);
        }
        JournalEntry journal = existing.get();
        if (journal.operationType() != JournalOperationType.WITHDRAW) {
            return new ExchangeResult(ExchangeStatus.REJECTED_INVALID, journal,
                    "Journal " + journalId + " is not a withdrawal");
        }
        if (journal.state() != JournalState.PREPARED) {
            return new ExchangeResult(ExchangeStatus.REJECTED_INVALID, journal,
                    "Journal " + journalId + " is not prepared");
        }
        try {
            JournalEntry rolledBack = repository.rollbackPreparedWithdraw(journalId, reason);
            library.refresh(rolledBack.centerId());
            notifyLibraryChanged(rolledBack.centerId());
            return new ExchangeResult(ExchangeStatus.OK, rolledBack, null);
        } catch (ExchangeRejectedException e) {
            return disputeAfterFailure(journalId, "Withdrawal rollback failed: " + e.getMessage());
        } catch (RuntimeException e) {
            logger.log(Level.SEVERE, "Failed to roll back withdrawal journal=" + journalId, e);
            return disputeAfterFailure(journalId, "Withdrawal rollback storage failure: " + e.getMessage());
        }
    }

    public ExchangeResult beginDestroy(CenterPosition position, UUID playerId) {
        Objects.requireNonNull(position, "position");
        try {
            Optional<JournalEntry> operation = repository.prepareDestroyAt(position, playerId);
            if (operation.isEmpty()) {
                return new ExchangeResult(ExchangeStatus.REJECTED_NOT_FOUND, null,
                        "No active music center at " + position);
            }
            library.removeSession(operation.get().centerId());
            notifyLibraryChanged(operation.get().centerId());
            return new ExchangeResult(ExchangeStatus.OK, operation.get(), null);
        } catch (RuntimeException e) {
            logger.log(Level.SEVERE, "Failed to prepare destruction at " + position, e);
            return new ExchangeResult(ExchangeStatus.FAILED, null, e.getMessage());
        }
    }

    public ExchangeResult beginDestroy(CenterPosition position, UUID instanceId, UUID playerId) {
        Objects.requireNonNull(position, "position");
        Objects.requireNonNull(instanceId, "instanceId");
        try {
            Optional<JournalEntry> operation = repository.prepareDestroy(instanceId, position, playerId);
            if (operation.isEmpty()) {
                return new ExchangeResult(ExchangeStatus.REJECTED_NOT_FOUND, null,
                        "No active music center instance " + instanceId + " at " + position);
            }
            library.removeSession(operation.get().centerId());
            notifyLibraryChanged(operation.get().centerId());
            return new ExchangeResult(ExchangeStatus.OK, operation.get(), null);
        } catch (RuntimeException e) {
            logger.log(Level.SEVERE, "Failed to prepare destruction center=" + instanceId
                    + " at " + position, e);
            return new ExchangeResult(ExchangeStatus.FAILED, null, e.getMessage());
        }
    }

    public ExchangeResult completeDestroy(UUID journalId) {
        return completeExpectedType(journalId, JournalOperationType.DESTROY, "Destruction");
    }

    public ExchangeResult disputeOperation(UUID journalId, String reason) {
        Objects.requireNonNull(journalId, "journalId");
        try {
            Optional<JournalEntry> disputed = repository.markDisputed(journalId, reason);
            if (disputed.isEmpty()) {
                return new ExchangeResult(ExchangeStatus.REJECTED_NOT_FOUND, null,
                        "Journal not found: " + journalId);
            }
            JournalEntry entry = disputed.get();
            library.refresh(entry.centerId());
            notifyLibraryChanged(entry.centerId());
            statusLog(entry, reason);
            return new ExchangeResult(ExchangeStatus.DISPUTED, entry, reason);
        } catch (RuntimeException e) {
            logger.log(Level.SEVERE, "Failed to dispute operation journal=" + journalId, e);
            return new ExchangeResult(ExchangeStatus.FAILED, null, e.getMessage());
        }
    }

    public List<JournalEntry> recoverInterruptedOperations() {
        List<JournalEntry> prepared = repository.findJournalsByState(JournalState.PREPARED);
        List<JournalEntry> recovered = new ArrayList<>();
        for (JournalEntry operation : prepared) {
            ExchangeResult result = disputeOperation(operation.id(),
                    "Interrupted " + operation.operationType() + " before confirmation");
            if (result.operation() != null) {
                recovered.add(result.operation());
            }
        }
        return recovered;
    }

    public List<JournalEntry> disputedOperations() {
        return repository.findJournalsByState(JournalState.DISPUTED);
    }

    public ExchangeResult confirmDisputedOperation(UUID journalId) {
        Objects.requireNonNull(journalId, "journalId");
        try {
            JournalEntry confirmed = repository.confirmDisputed(journalId);
            return new ExchangeResult(ExchangeStatus.OK, confirmed, null);
        } catch (ExchangeRejectedException e) {
            return new ExchangeResult(e.status(), null, e.getMessage());
        } catch (RuntimeException e) {
            logger.log(Level.SEVERE, "Failed to confirm disputed journal=" + journalId, e);
            return new ExchangeResult(ExchangeStatus.FAILED, null, e.getMessage());
        }
    }

    public Set<UUID> blockedItemIds() {
        return repository.blockedItemIds();
    }

    public boolean isBlocked(UUID itemId) {
        return repository.isBlocked(itemId);
    }

    public boolean isRetired(UUID itemId) {
        return repository.isRetired(itemId);
    }

    private ExchangeResult completeExpectedType(UUID journalId, JournalOperationType expectedType, String label) {
        Objects.requireNonNull(journalId, "journalId");
        try {
            JournalEntry committed = repository.completeOperation(journalId, expectedType);
            return new ExchangeResult(ExchangeStatus.OK, committed, null);
        } catch (ExchangeRejectedException e) {
            Optional<JournalEntry> existing = repository.findJournal(journalId);
            if (existing.isEmpty()) {
                return new ExchangeResult(ExchangeStatus.REJECTED_NOT_FOUND, null, e.getMessage());
            }
            JournalEntry journal = existing.get();
            if (journal.operationType() != expectedType) {
                return new ExchangeResult(ExchangeStatus.REJECTED_INVALID, journal,
                        label + " confirmation type mismatch for journal " + journalId);
            }
            if (journal.state() == JournalState.COMMITTED) {
                return new ExchangeResult(ExchangeStatus.OK, journal, null);
            }
            return new ExchangeResult(ExchangeStatus.REJECTED_INVALID, journal, e.getMessage());
        } catch (RuntimeException e) {
            logger.log(Level.SEVERE, "Failed to commit " + label.toLowerCase() + " journal=" + journalId, e);
            Optional<JournalEntry> existing = repository.findJournal(journalId);
            if (existing.isEmpty()) {
                return new ExchangeResult(ExchangeStatus.FAILED, null, e.getMessage());
            }
            JournalEntry journal = existing.get();
            if (journal.operationType() != expectedType) {
                return new ExchangeResult(ExchangeStatus.REJECTED_INVALID, journal,
                        label + " confirmation type mismatch for journal " + journalId);
            }
            if (journal.state() != JournalState.PREPARED) {
                return new ExchangeResult(ExchangeStatus.FAILED, journal, e.getMessage());
            }
            return disputeAfterFailure(journalId, label + " storage failure: " + e.getMessage());
        }
    }

    private ExchangeResult disputeAfterFailure(UUID journalId, String reason) {
        ExchangeResult result = disputeOperation(journalId, reason);
        if (result.operation() != null) {
            return new ExchangeResult(ExchangeStatus.DISPUTED, result.operation(), reason);
        }
        return new ExchangeResult(ExchangeStatus.FAILED, null, reason);
    }

    private void notifyLibraryChanged(UUID centerId) {
        if (centerId == null) {
            return;
        }
        try {
            libraryChangeListener.accept(centerId);
        } catch (RuntimeException e) {
            logger.log(Level.WARNING, "Music center library change listener failed center=" + centerId, e);
        }
    }

    private void statusLog(JournalEntry entry, String reason) {
        logger.warning("Disputed music center operation id=" + entry.id()
                + " type=" + entry.operationType()
                + " center=" + entry.centerId()
                + " items=" + entry.items().size()
                + " reason=" + reason);
    }
}
