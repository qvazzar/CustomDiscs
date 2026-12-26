package me.Navoei.customdiscsplugin.musiccenter;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Types;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.logging.Logger;

/**
 * SQL access for the music center library, journal and blocked items. Contains no Bukkit types.
 */
public final class MusicCenterRepository {

    public static final int SLOT_COUNT = 36;

    private final MusicCenterDatabase database;
    private final Logger logger;

    public MusicCenterRepository(MusicCenterDatabase database, Logger logger) {
        this.database = Objects.requireNonNull(database, "database");
        this.logger = Objects.requireNonNull(logger, "logger");
    }

    public List<CenterRecord> findActiveCentersInChunk(UUID worldId, int chunkX, int chunkZ) {
        int minX = chunkX * 16;
        int maxX = minX + 15;
        int minZ = chunkZ * 16;
        int maxZ = minZ + 15;
        return database.query(connection -> {
            List<CenterRecord> centers = new ArrayList<>();
            try (PreparedStatement statement = connection.prepareStatement("""
                    SELECT id, world_id, x, y, z, state_version, shuffle, repeat_mode, selected_disc_id,
                           status, created_at, updated_at
                    FROM music_centers
                    WHERE status = 'ACTIVE' AND world_id = ? AND x BETWEEN ? AND ? AND z BETWEEN ? AND ?
                    ORDER BY x, y, z""")) {
                statement.setString(1, worldId.toString());
                statement.setInt(2, minX);
                statement.setInt(3, maxX);
                statement.setInt(4, minZ);
                statement.setInt(5, maxZ);
                try (ResultSet resultSet = statement.executeQuery()) {
                    while (resultSet.next()) {
                        centers.add(mapCenter(resultSet));
                    }
                }
            }
            return centers;
        });
    }

    public Optional<CenterRecord> findActiveCenterAt(CenterPosition position) {
        return database.query(connection -> findActiveCenterAt(connection, position));
    }

    public Optional<CenterRecord> findCenterById(UUID centerId) {
        return database.query(connection -> findCenterById(connection, centerId));
    }

    public List<CenterRecord> findActiveCenters() {
        return database.query(connection -> {
            List<CenterRecord> centers = new ArrayList<>();
            try (PreparedStatement statement = connection.prepareStatement("""
                    SELECT id, world_id, x, y, z, state_version, shuffle, repeat_mode, selected_disc_id,
                           status, created_at, updated_at
                    FROM music_centers
                    WHERE status = 'ACTIVE'
                    ORDER BY world_id, x, y, z""");
                 ResultSet resultSet = statement.executeQuery()) {
                while (resultSet.next()) {
                    centers.add(mapCenter(resultSet));
                }
            }
            return centers;
        });
    }

    public CenterRecord createActiveCenter(CenterPosition position) {
        return createActiveCenter(position, UUID.randomUUID());
    }

    public CenterRecord createActiveCenter(CenterPosition position, UUID centerId) {
        Objects.requireNonNull(position, "position");
        Objects.requireNonNull(centerId, "centerId");
        long now = System.currentTimeMillis();
        return database.inTransaction(connection -> {
            Optional<CenterRecord> existingById = findCenterById(connection, centerId);
            if (existingById.isPresent()) {
                CenterRecord existing = existingById.get();
                if (!existing.position().equals(position)) {
                    throw new MusicCenterStorageException("Center id " + centerId
                            + " is already used at another position");
                }
                if (existing.status() == CenterStatus.ACTIVE) {
                    return existing;
                }
            }
            long detachedAt = System.currentTimeMillis();
            try (PreparedStatement detach = connection.prepareStatement("""
                    UPDATE music_centers
                    SET status = 'DETACHED', updated_at = ?
                    WHERE world_id = ? AND x = ? AND y = ? AND z = ? AND status = 'ACTIVE' AND id <> ?""")) {
                detach.setLong(1, detachedAt);
                detach.setString(2, position.worldId().toString());
                detach.setInt(3, position.x());
                detach.setInt(4, position.y());
                detach.setInt(5, position.z());
                detach.setString(6, centerId.toString());
                detach.executeUpdate();
            }
            if (existingById.isPresent()) {
                try (PreparedStatement activate = connection.prepareStatement("""
                        UPDATE music_centers
                        SET status = 'ACTIVE', updated_at = ?
                        WHERE id = ?""")) {
                    activate.setLong(1, now);
                    activate.setString(2, centerId.toString());
                    activate.executeUpdate();
                }
                return findCenterById(connection, centerId)
                        .orElseThrow(() -> new MusicCenterStorageException("Center " + centerId + " disappeared"));
            }
            try (PreparedStatement insert = connection.prepareStatement("""
                    INSERT INTO music_centers (
                        id, world_id, x, y, z, state_version, shuffle, repeat_mode,
                        selected_disc_id, status, created_at, updated_at
                    ) VALUES (?, ?, ?, ?, ?, 0, 0, 'OFF', NULL, 'ACTIVE', ?, ?)""")) {
                insert.setString(1, centerId.toString());
                insert.setString(2, position.worldId().toString());
                insert.setInt(3, position.x());
                insert.setInt(4, position.y());
                insert.setInt(5, position.z());
                insert.setLong(6, now);
                insert.setLong(7, now);
                insert.executeUpdate();
            }
            return new CenterRecord(centerId, position, 0, false, RepeatMode.OFF, null,
                    CenterStatus.ACTIVE, now, now);
        });
    }

    public Optional<CenterRecord> detachCenter(UUID centerId) {
        Objects.requireNonNull(centerId, "centerId");
        return database.inTransaction(connection -> {
            try (PreparedStatement statement = connection.prepareStatement("""
                    UPDATE music_centers
                    SET status = 'DETACHED', updated_at = ?
                    WHERE id = ? AND status = 'ACTIVE'""")) {
                statement.setLong(1, System.currentTimeMillis());
                statement.setString(2, centerId.toString());
                statement.executeUpdate();
            }
            return findCenterById(connection, centerId);
        });
    }

    public CenterRecord saveCenterSettings(UUID centerId, long expectedVersion, boolean shuffle,
                                           RepeatMode repeatMode, UUID selectedDiscId) {
        Objects.requireNonNull(centerId, "centerId");
        Objects.requireNonNull(repeatMode, "repeatMode");
        return database.inTransaction(connection -> {
            if (selectedDiscId != null) {
                try (PreparedStatement check = connection.prepareStatement("""
                        SELECT 1 FROM music_discs WHERE id = ? AND center_id = ?""")) {
                    check.setString(1, selectedDiscId.toString());
                    check.setString(2, centerId.toString());
                    try (ResultSet resultSet = check.executeQuery()) {
                        if (!resultSet.next()) {
                            throw new ExchangeRejectedException(ExchangeStatus.REJECTED_NOT_FOUND,
                                    "Selected disc does not belong to center " + centerId);
                        }
                    }
                }
            }
            long now = System.currentTimeMillis();
            try (PreparedStatement update = connection.prepareStatement("""
                    UPDATE music_centers
                    SET state_version = state_version + 1,
                        shuffle = ?,
                        repeat_mode = ?,
                        selected_disc_id = ?,
                        updated_at = ?
                    WHERE id = ? AND status = 'ACTIVE' AND state_version = ?""")) {
                update.setInt(1, shuffle ? 1 : 0);
                update.setString(2, repeatMode.name());
                if (selectedDiscId == null) {
                    update.setNull(3, Types.VARCHAR);
                } else {
                    update.setString(3, selectedDiscId.toString());
                }
                update.setLong(4, now);
                update.setString(5, centerId.toString());
                update.setLong(6, expectedVersion);
                int updated = update.executeUpdate();
                if (updated == 0) {
                    throw new StaleStateException("Center " + centerId
                            + " state version " + expectedVersion + " is outdated");
                }
            }
            return findCenterById(connection, centerId)
                    .orElseThrow(() -> new MusicCenterStorageException("Center " + centerId + " disappeared"));
        });
    }

    /**
     * Moves or swaps two library slots in one transaction. The center version must still match the caller's
     * snapshot and neither slot may be reserved by a prepared exchange operation.
     */
    public CenterRecord moveDisc(UUID centerId, long expectedVersion, int sourceSlot, int targetSlot) {
        Objects.requireNonNull(centerId, "centerId");
        validateSlot(sourceSlot);
        validateSlot(targetSlot);
        return database.inTransaction(connection -> {
            CenterRecord center = findCenterById(connection, centerId)
                    .orElseThrow(() -> new ExchangeRejectedException(ExchangeStatus.REJECTED_NOT_FOUND,
                            "Center not found: " + centerId));
            if (center.status() != CenterStatus.ACTIVE) {
                throw new ExchangeRejectedException(ExchangeStatus.REJECTED_CENTER_NOT_READY,
                        "Center is not active: " + centerId);
            }
            if (center.stateVersion() != expectedVersion) {
                throw new StaleStateException("Center " + centerId
                        + " state version " + expectedVersion + " is outdated");
            }
            if (isSlotReserved(connection, centerId, sourceSlot, null)
                    || isSlotReserved(connection, centerId, targetSlot, null)) {
                throw new ExchangeRejectedException(ExchangeStatus.REJECTED_SLOT_OCCUPIED,
                        "Library slot is reserved by an exchange operation");
            }
            DiscRecord source = findDiscAt(connection, centerId, sourceSlot)
                    .orElseThrow(() -> new ExchangeRejectedException(ExchangeStatus.REJECTED_NOT_FOUND,
                            "Disc not found in slot " + sourceSlot));
            if (sourceSlot == targetSlot) {
                return center;
            }
            Optional<DiscRecord> target = findDiscAt(connection, centerId, targetSlot);
            long now = System.currentTimeMillis();
            deleteDisc(connection, source.id());
            if (target.isPresent()) {
                deleteDisc(connection, target.get().id());
            }
            insertDiscPreservingCreatedAt(connection, source.id(), centerId, targetSlot,
                    source.itemData(), source.createdAt(), now);
            if (target.isPresent()) {
                DiscRecord targetDisc = target.get();
                insertDiscPreservingCreatedAt(connection, targetDisc.id(), centerId, sourceSlot,
                        targetDisc.itemData(), targetDisc.createdAt(), now);
            }
            bumpCenterVersion(connection, centerId, now);
            return findCenterById(connection, centerId)
                    .orElseThrow(() -> new MusicCenterStorageException("Center " + centerId + " disappeared"));
        });
    }

    public List<DiscRecord> findDiscs(UUID centerId) {
        Objects.requireNonNull(centerId, "centerId");
        return database.query(connection -> findDiscs(connection, centerId));
    }

    public Optional<DiscRecord> findDiscAt(UUID centerId, int slot) {
        Objects.requireNonNull(centerId, "centerId");
        return database.query(connection -> findDiscAt(connection, centerId, slot));
    }

    public JournalEntry prepareDeposit(UUID centerId, UUID playerId, int slot, byte[] itemData, UUID newItemId) {
        Objects.requireNonNull(centerId, "centerId");
        Objects.requireNonNull(playerId, "playerId");
        Objects.requireNonNull(itemData, "itemData");
        Objects.requireNonNull(newItemId, "newItemId");
        validateSlot(slot);
        if (itemData.length == 0) {
            throw new ExchangeRejectedException(ExchangeStatus.REJECTED_INVALID, "Empty item snapshot");
        }
        byte[] data = itemData.clone();
        return database.inTransaction(connection -> {
            CenterRecord center = findCenterById(connection, centerId)
                    .orElseThrow(() -> new ExchangeRejectedException(ExchangeStatus.REJECTED_NOT_FOUND,
                            "Center not found: " + centerId));
            if (center.status() != CenterStatus.ACTIVE) {
                throw new ExchangeRejectedException(ExchangeStatus.REJECTED_CENTER_NOT_READY,
                        "Center is not active: " + centerId);
            }
            if (findDiscAt(connection, centerId, slot).isPresent()
                    || isSlotReserved(connection, centerId, slot, null)) {
                throw new ExchangeRejectedException(ExchangeStatus.REJECTED_SLOT_OCCUPIED,
                        "Center slot " + slot + " is occupied or reserved");
            }
            if (isBlocked(connection, newItemId) || isRetired(connection, newItemId)) {
                throw new ExchangeRejectedException(ExchangeStatus.REJECTED_BLOCKED,
                        "Item is blocked: " + newItemId);
            }
            UUID journalId = UUID.randomUUID();
            long now = System.currentTimeMillis();
            insertJournal(connection, journalId, JournalOperationType.DEPOSIT, JournalState.PREPARED,
                    centerId, playerId, null, slot, null, now);
            insertJournalItem(connection, journalId, newItemId, slot, data);
            return loadJournal(connection, journalId)
                    .orElseThrow(() -> new MusicCenterStorageException("Journal " + journalId + " not found"));
        });
    }

    /**
     * Reserves a library slot that is still occupied by a held disc for an incoming replacement item. The existing
     * disc stays in the library until the pending swap is moved or extracted.
     */
    public JournalEntry prepareReplacementDeposit(UUID centerId, UUID playerId, int slot, byte[] itemData,
                                                  UUID newItemId, UUID expectedExistingId) {
        Objects.requireNonNull(centerId, "centerId");
        Objects.requireNonNull(playerId, "playerId");
        Objects.requireNonNull(itemData, "itemData");
        Objects.requireNonNull(newItemId, "newItemId");
        Objects.requireNonNull(expectedExistingId, "expectedExistingId");
        validateSlot(slot);
        if (itemData.length == 0) {
            throw new ExchangeRejectedException(ExchangeStatus.REJECTED_INVALID, "Empty item snapshot");
        }
        byte[] data = itemData.clone();
        return database.inTransaction(connection -> {
            CenterRecord center = findCenterById(connection, centerId)
                    .orElseThrow(() -> new ExchangeRejectedException(ExchangeStatus.REJECTED_NOT_FOUND,
                            "Center not found: " + centerId));
            if (center.status() != CenterStatus.ACTIVE) {
                throw new ExchangeRejectedException(ExchangeStatus.REJECTED_CENTER_NOT_READY,
                        "Center is not active: " + centerId);
            }
            DiscRecord existing = findDiscAt(connection, centerId, slot)
                    .orElseThrow(() -> new ExchangeRejectedException(ExchangeStatus.REJECTED_NOT_FOUND,
                            "Disc not found in slot " + slot));
            if (!existing.id().equals(expectedExistingId)) {
                throw new ExchangeRejectedException(ExchangeStatus.REJECTED_STALE,
                        "Center slot " + slot + " changed before replacement");
            }
            if (isSlotReserved(connection, centerId, slot, null)) {
                throw new ExchangeRejectedException(ExchangeStatus.REJECTED_SLOT_OCCUPIED,
                        "Center slot " + slot + " is already reserved");
            }
            if (isBlocked(connection, newItemId) || isRetired(connection, newItemId)) {
                throw new ExchangeRejectedException(ExchangeStatus.REJECTED_BLOCKED,
                        "Item is blocked: " + newItemId);
            }
            UUID journalId = UUID.randomUUID();
            long now = System.currentTimeMillis();
            insertJournal(connection, journalId, JournalOperationType.DEPOSIT, JournalState.PREPARED,
                    centerId, playerId, null, slot, null, now);
            insertJournalItem(connection, journalId, newItemId, slot, data);
            return loadJournal(connection, journalId)
                    .orElseThrow(() -> new MusicCenterStorageException("Journal " + journalId + " not found"));
        });
    }

    /**
     * Moves the held disc from the reserved slot to a free library slot and commits the pending replacement item
     * into the freed slot in one transaction.
     */
    public JournalEntry commitReplacementMove(UUID journalId, UUID expectedExistingId, int targetSlot) {
        Objects.requireNonNull(journalId, "journalId");
        Objects.requireNonNull(expectedExistingId, "expectedExistingId");
        validateSlot(targetSlot);
        return database.inTransaction(connection -> {
            JournalEntry journal = requireJournal(connection, journalId);
            if (journal.operationType() != JournalOperationType.DEPOSIT
                    || journal.state() != JournalState.PREPARED
                    || journal.targetSlot() == null
                    || journal.items().size() != 1) {
                throw new ExchangeRejectedException(ExchangeStatus.REJECTED_INVALID,
                        "Journal " + journalId + " is not a pending replacement deposit");
            }
            int sourceSlot = journal.targetSlot();
            validateSlot(sourceSlot);
            if (sourceSlot == targetSlot) {
                throw new ExchangeRejectedException(ExchangeStatus.REJECTED_INVALID,
                        "Replacement target must be a different slot");
            }
            CenterRecord center = findCenterById(connection, journal.centerId())
                    .orElseThrow(() -> new ExchangeRejectedException(ExchangeStatus.REJECTED_NOT_FOUND,
                            "Center not found: " + journal.centerId()));
            if (center.status() != CenterStatus.ACTIVE) {
                throw new ExchangeRejectedException(ExchangeStatus.REJECTED_CENTER_NOT_READY,
                        "Center is not active: " + journal.centerId());
            }
            DiscRecord existing = findDiscAt(connection, journal.centerId(), sourceSlot)
                    .orElseThrow(() -> new ExchangeRejectedException(ExchangeStatus.REJECTED_NOT_FOUND,
                            "Disc not found in slot " + sourceSlot));
            if (!existing.id().equals(expectedExistingId)) {
                throw new ExchangeRejectedException(ExchangeStatus.REJECTED_STALE,
                        "Held disc changed in slot " + sourceSlot);
            }
            if (findDiscAt(connection, journal.centerId(), targetSlot).isPresent()
                    || isSlotReserved(connection, journal.centerId(), targetSlot, null)
                    || isSlotReserved(connection, journal.centerId(), sourceSlot, journalId)) {
                throw new ExchangeRejectedException(ExchangeStatus.REJECTED_SLOT_OCCUPIED,
                        "Target library slot " + targetSlot + " is occupied or reserved");
            }
            JournalItem incoming = journal.items().getFirst();
            if (isBlocked(connection, incoming.itemId()) || isRetired(connection, incoming.itemId())) {
                throw new ExchangeRejectedException(ExchangeStatus.REJECTED_BLOCKED,
                        "Item is blocked: " + incoming.itemId());
            }
            long now = System.currentTimeMillis();
            deleteDisc(connection, existing.id());
            insertDiscPreservingCreatedAt(connection, existing.id(), journal.centerId(), targetSlot,
                    existing.itemData(), existing.createdAt(), now);
            insertDisc(connection, incoming.itemId(), journal.centerId(), sourceSlot, incoming.itemData(), now);
            bumpCenterVersion(connection, journal.centerId(), now);
            updateJournalState(connection, journalId, JournalState.COMMITTED, null, now);
            return loadJournal(connection, journalId)
                    .orElseThrow(() -> new MusicCenterStorageException("Journal " + journalId + " not found"));
        });
    }

    /**
     * Removes and retires the held disc for extraction to the player while keeping the pending replacement deposit
     * prepared in the same slot.
     */
    public JournalEntry beginReplacementWithdraw(UUID pendingDepositJournalId, UUID playerId,
                                                 UUID expectedExistingId) {
        Objects.requireNonNull(pendingDepositJournalId, "pendingDepositJournalId");
        Objects.requireNonNull(playerId, "playerId");
        Objects.requireNonNull(expectedExistingId, "expectedExistingId");
        return database.inTransaction(connection -> {
            JournalEntry pending = requireJournal(connection, pendingDepositJournalId);
            if (pending.operationType() != JournalOperationType.DEPOSIT
                    || pending.state() != JournalState.PREPARED
                    || pending.targetSlot() == null
                    || pending.items().size() != 1) {
                throw new ExchangeRejectedException(ExchangeStatus.REJECTED_INVALID,
                        "Journal " + pendingDepositJournalId + " is not a pending replacement deposit");
            }
            int slot = pending.targetSlot();
            validateSlot(slot);
            CenterRecord center = findCenterById(connection, pending.centerId())
                    .orElseThrow(() -> new ExchangeRejectedException(ExchangeStatus.REJECTED_NOT_FOUND,
                            "Center not found: " + pending.centerId()));
            if (center.status() != CenterStatus.ACTIVE) {
                throw new ExchangeRejectedException(ExchangeStatus.REJECTED_CENTER_NOT_READY,
                        "Center is not active: " + pending.centerId());
            }
            DiscRecord existing = findDiscAt(connection, pending.centerId(), slot)
                    .orElseThrow(() -> new ExchangeRejectedException(ExchangeStatus.REJECTED_NOT_FOUND,
                            "Disc not found in slot " + slot));
            if (!existing.id().equals(expectedExistingId)) {
                throw new ExchangeRejectedException(ExchangeStatus.REJECTED_STALE,
                        "Held disc changed in slot " + slot);
            }
            if (isSlotReserved(connection, pending.centerId(), slot, pendingDepositJournalId)) {
                throw new ExchangeRejectedException(ExchangeStatus.REJECTED_SLOT_OCCUPIED,
                        "Center slot " + slot + " is reserved by another operation");
            }
            JournalItem incoming = pending.items().getFirst();
            if (isBlocked(connection, incoming.itemId()) || isRetired(connection, incoming.itemId())) {
                throw new ExchangeRejectedException(ExchangeStatus.REJECTED_BLOCKED,
                        "Item is blocked: " + incoming.itemId());
            }
            UUID journalId = UUID.randomUUID();
            long now = System.currentTimeMillis();
            insertJournal(connection, journalId, JournalOperationType.WITHDRAW, JournalState.PREPARED,
                    pending.centerId(), playerId, slot, null, null, now);
            insertJournalItem(connection, journalId, existing.id(), slot, existing.itemData());
            try (PreparedStatement retire = connection.prepareStatement("""
                    INSERT INTO retired_items (item_id, journal_id, reason, created_at)
                    VALUES (?, ?, 'withdraw', ?)""")) {
                retire.setString(1, existing.id().toString());
                retire.setString(2, journalId.toString());
                retire.setLong(3, now);
                retire.executeUpdate();
            }
            deleteDisc(connection, existing.id());
            try (PreparedStatement update = connection.prepareStatement("""
                    UPDATE music_centers
                    SET state_version = state_version + 1,
                        selected_disc_id = CASE WHEN selected_disc_id = ? THEN NULL ELSE selected_disc_id END,
                        updated_at = ?
                    WHERE id = ?""")) {
                update.setString(1, existing.id().toString());
                update.setLong(2, now);
                update.setString(3, pending.centerId().toString());
                update.executeUpdate();
            }
            return loadJournal(connection, journalId)
                    .orElseThrow(() -> new MusicCenterStorageException("Journal " + journalId + " not found"));
        });
    }

    /**
     * Restores the held disc to its library slot after an aborted pending replacement extraction. The pending
     * deposit journal stays prepared in the same slot.
     */
    public JournalEntry rollbackReplacementWithdraw(UUID withdrawJournalId, String reason) {
        Objects.requireNonNull(withdrawJournalId, "withdrawJournalId");
        String message = reason == null || reason.isBlank() ? "replacement withdrawal cancelled" : reason;
        return database.inTransaction(connection -> {
            JournalEntry journal = requireJournal(connection, withdrawJournalId);
            if (journal.operationType() != JournalOperationType.WITHDRAW
                    || journal.state() != JournalState.PREPARED
                    || journal.sourceSlot() == null
                    || journal.items().size() != 1) {
                throw new ExchangeRejectedException(ExchangeStatus.REJECTED_INVALID,
                        "Journal " + withdrawJournalId + " is not a prepared replacement withdrawal");
            }
            int slot = journal.sourceSlot();
            validateSlot(slot);
            CenterRecord center = findCenterById(connection, journal.centerId())
                    .orElseThrow(() -> new ExchangeRejectedException(ExchangeStatus.REJECTED_CENTER_NOT_READY,
                            "Center not found for replacement rollback: " + journal.centerId()));
            if (center.status() != CenterStatus.ACTIVE) {
                throw new ExchangeRejectedException(ExchangeStatus.REJECTED_CENTER_NOT_READY,
                        "Center is not active for replacement rollback: " + journal.centerId());
            }
            if (findDiscAt(connection, journal.centerId(), slot).isPresent()) {
                throw new ExchangeRejectedException(ExchangeStatus.REJECTED_SLOT_OCCUPIED,
                        "Center slot " + slot + " is occupied during replacement rollback");
            }
            if (hasNonDepositReservationExcluding(connection, journal.centerId(), slot, withdrawJournalId)) {
                throw new ExchangeRejectedException(ExchangeStatus.REJECTED_SLOT_OCCUPIED,
                        "Center slot " + slot + " is reserved by another operation");
            }
            JournalItem item = journal.items().getFirst();
            if (findDiscById(connection, item.itemId()).isPresent()) {
                throw new ExchangeRejectedException(ExchangeStatus.REJECTED_BLOCKED,
                        "Disc " + item.itemId() + " already exists during replacement rollback");
            }
            long now = System.currentTimeMillis();
            insertDisc(connection, item.itemId(), journal.centerId(), slot, item.itemData(), now);
            bumpCenterVersion(connection, journal.centerId(), now);
            try (PreparedStatement unretire = connection.prepareStatement("""
                    DELETE FROM retired_items WHERE item_id = ? AND journal_id = ?""")) {
                unretire.setString(1, item.itemId().toString());
                unretire.setString(2, withdrawJournalId.toString());
                unretire.executeUpdate();
            }
            updateJournalState(connection, withdrawJournalId, JournalState.ABORTED, message, now);
            return loadJournal(connection, withdrawJournalId)
                    .orElseThrow(() -> new MusicCenterStorageException("Journal " + withdrawJournalId + " not found"));
        });
    }

    /**
     * Commits both the pending replacement deposit and its extraction withdrawal after the held disc was delivered
     * to the player.
     */
    public JournalEntry completeReplacementExtraction(UUID pendingDepositJournalId, UUID withdrawJournalId) {
        Objects.requireNonNull(pendingDepositJournalId, "pendingDepositJournalId");
        Objects.requireNonNull(withdrawJournalId, "withdrawJournalId");
        return database.inTransaction(connection -> {
            JournalEntry pending = requireJournal(connection, pendingDepositJournalId);
            JournalEntry withdrawal = requireJournal(connection, withdrawJournalId);
            if (pending.operationType() != JournalOperationType.DEPOSIT
                    || pending.state() != JournalState.PREPARED
                    || pending.targetSlot() == null
                    || pending.items().size() != 1
                    || withdrawal.operationType() != JournalOperationType.WITHDRAW
                    || withdrawal.state() != JournalState.PREPARED
                    || withdrawal.sourceSlot() == null
                    || withdrawal.items().size() != 1
                    || !pending.centerId().equals(withdrawal.centerId())
                    || !pending.targetSlot().equals(withdrawal.sourceSlot())) {
                throw new ExchangeRejectedException(ExchangeStatus.REJECTED_INVALID,
                        "Replacement journals do not match");
            }
            int slot = pending.targetSlot();
            validateSlot(slot);
            CenterRecord center = findCenterById(connection, pending.centerId())
                    .orElseThrow(() -> new ExchangeRejectedException(ExchangeStatus.REJECTED_NOT_FOUND,
                            "Center not found: " + pending.centerId()));
            if (center.status() != CenterStatus.ACTIVE) {
                throw new ExchangeRejectedException(ExchangeStatus.REJECTED_CENTER_NOT_READY,
                        "Center is not active: " + pending.centerId());
            }
            if (findDiscAt(connection, pending.centerId(), slot).isPresent()
                    || isSlotReservedExcluding(connection, pending.centerId(), slot,
                    Set.of(pendingDepositJournalId, withdrawJournalId))) {
                throw new ExchangeRejectedException(ExchangeStatus.REJECTED_SLOT_OCCUPIED,
                        "Center slot " + slot + " is occupied or reserved");
            }
            JournalItem incoming = pending.items().getFirst();
            if (isBlocked(connection, incoming.itemId()) || isRetired(connection, incoming.itemId())) {
                throw new ExchangeRejectedException(ExchangeStatus.REJECTED_BLOCKED,
                        "Item is blocked: " + incoming.itemId());
            }
            long now = System.currentTimeMillis();
            insertDisc(connection, incoming.itemId(), pending.centerId(), slot, incoming.itemData(), now);
            bumpCenterVersion(connection, pending.centerId(), now);
            updateJournalState(connection, withdrawJournalId, JournalState.COMMITTED, null, now);
            updateJournalState(connection, pendingDepositJournalId, JournalState.COMMITTED, null, now);
            return loadJournal(connection, pendingDepositJournalId)
                    .orElseThrow(() -> new MusicCenterStorageException(
                            "Journal " + pendingDepositJournalId + " not found"));
        });
    }

    /**
     * Atomically prepares an exchange between a library disc and a player item: the outgoing disc is retired and
     * removed immediately, the incoming item is inserted only on commit.
     */
    public JournalEntry prepareExchange(UUID centerId, UUID playerId, int slot, byte[] incomingData,
                                        UUID incomingItemId, UUID expectedOutgoingId) {
        Objects.requireNonNull(centerId, "centerId");
        Objects.requireNonNull(playerId, "playerId");
        Objects.requireNonNull(incomingData, "incomingData");
        Objects.requireNonNull(incomingItemId, "incomingItemId");
        Objects.requireNonNull(expectedOutgoingId, "expectedOutgoingId");
        validateSlot(slot);
        if (incomingData.length == 0) {
            throw new ExchangeRejectedException(ExchangeStatus.REJECTED_INVALID, "Empty incoming snapshot");
        }
        byte[] data = incomingData.clone();
        return database.inTransaction(connection -> {
            CenterRecord center = findCenterById(connection, centerId)
                    .orElseThrow(() -> new ExchangeRejectedException(ExchangeStatus.REJECTED_NOT_FOUND,
                            "Center not found: " + centerId));
            if (center.status() != CenterStatus.ACTIVE) {
                throw new ExchangeRejectedException(ExchangeStatus.REJECTED_CENTER_NOT_READY,
                        "Center is not active: " + centerId);
            }
            if (isSlotReserved(connection, centerId, slot, null)) {
                throw new ExchangeRejectedException(ExchangeStatus.REJECTED_SLOT_OCCUPIED,
                        "Center slot " + slot + " is reserved");
            }
            DiscRecord outgoing = findDiscAt(connection, centerId, slot)
                    .orElseThrow(() -> new ExchangeRejectedException(ExchangeStatus.REJECTED_NOT_FOUND,
                            "Disc not found in slot " + slot));
            if (!outgoing.id().equals(expectedOutgoingId)) {
                throw new ExchangeRejectedException(ExchangeStatus.REJECTED_STALE,
                        "Center slot " + slot + " changed before exchange");
            }
            if (isBlocked(connection, outgoing.id()) || isRetired(connection, outgoing.id())
                    || isBlocked(connection, incomingItemId) || isRetired(connection, incomingItemId)) {
                throw new ExchangeRejectedException(ExchangeStatus.REJECTED_BLOCKED,
                        "Exchange item is blocked");
            }
            UUID journalId = UUID.randomUUID();
            long now = System.currentTimeMillis();
            insertJournal(connection, journalId, JournalOperationType.EXCHANGE, JournalState.PREPARED,
                    centerId, playerId, slot, slot, null, now);
            insertJournalItem(connection, journalId, outgoing.id(), slot, outgoing.itemData());
            insertJournalItem(connection, journalId, incomingItemId, slot, data);
            try (PreparedStatement retire = connection.prepareStatement("""
                    INSERT INTO retired_items (item_id, journal_id, reason, created_at)
                    VALUES (?, ?, 'exchange', ?)""")) {
                retire.setString(1, outgoing.id().toString());
                retire.setString(2, journalId.toString());
                retire.setLong(3, now);
                retire.executeUpdate();
            }
            deleteDisc(connection, outgoing.id());
            try (PreparedStatement update = connection.prepareStatement("""
                    UPDATE music_centers
                    SET state_version = state_version + 1,
                        selected_disc_id = CASE WHEN selected_disc_id = ? THEN NULL ELSE selected_disc_id END,
                        updated_at = ?
                    WHERE id = ?""")) {
                update.setString(1, outgoing.id().toString());
                update.setLong(2, now);
                update.setString(3, centerId.toString());
                update.executeUpdate();
            }
            return loadJournal(connection, journalId)
                    .orElseThrow(() -> new MusicCenterStorageException("Journal " + journalId + " not found"));
        });
    }

    /**
     * Inserts the incoming exchange item into the reserved library slot after the player inventory was saved.
     */
    public JournalEntry completeExchange(UUID journalId, UUID outgoingId) {
        Objects.requireNonNull(journalId, "journalId");
        Objects.requireNonNull(outgoingId, "outgoingId");
        return database.inTransaction(connection -> {
            JournalEntry journal = requireJournal(connection, journalId);
            if (journal.operationType() != JournalOperationType.EXCHANGE
                    || journal.state() != JournalState.PREPARED
                    || journal.sourceSlot() == null) {
                throw new ExchangeRejectedException(ExchangeStatus.REJECTED_INVALID,
                        "Journal " + journalId + " is not a prepared exchange");
            }
            int slot = journal.sourceSlot();
            validateSlot(slot);
            CenterRecord center = findCenterById(connection, journal.centerId())
                    .orElseThrow(() -> new ExchangeRejectedException(ExchangeStatus.REJECTED_NOT_FOUND,
                            "Center not found: " + journal.centerId()));
            if (center.status() != CenterStatus.ACTIVE) {
                throw new ExchangeRejectedException(ExchangeStatus.REJECTED_CENTER_NOT_READY,
                        "Center is not active: " + journal.centerId());
            }
            if (journal.items().size() != 2) {
                throw new ExchangeRejectedException(ExchangeStatus.REJECTED_INVALID,
                        "Exchange journal " + journalId + " has an invalid item count");
            }
            JournalItem incoming = null;
            JournalItem outgoing = null;
            for (JournalItem item : journal.items()) {
                if (item.itemId().equals(outgoingId)) {
                    outgoing = item;
                } else {
                    incoming = item;
                }
            }
            if (incoming == null || outgoing == null) {
                throw new ExchangeRejectedException(ExchangeStatus.REJECTED_INVALID,
                        "Exchange journal " + journalId + " does not match its items");
            }
            if (findDiscAt(connection, journal.centerId(), slot).isPresent()
                    || isSlotReserved(connection, journal.centerId(), slot, journalId)) {
                throw new ExchangeRejectedException(ExchangeStatus.REJECTED_SLOT_OCCUPIED,
                        "Center slot " + slot + " is occupied or reserved");
            }
            if (isBlocked(connection, incoming.itemId()) || isRetired(connection, incoming.itemId())) {
                throw new ExchangeRejectedException(ExchangeStatus.REJECTED_BLOCKED,
                        "Exchange item is blocked: " + incoming.itemId());
            }
            long now = System.currentTimeMillis();
            insertDisc(connection, incoming.itemId(), journal.centerId(), slot, incoming.itemData(), now);
            bumpCenterVersion(connection, journal.centerId(), now);
            updateJournalState(connection, journalId, JournalState.COMMITTED, null, now);
            return loadJournal(connection, journalId)
                    .orElseThrow(() -> new MusicCenterStorageException("Journal " + journalId + " not found"));
        });
    }

    /**
     * Restores the outgoing exchange disc when the exchange fails before the player inventory mutation.
     */
    public JournalEntry rollbackExchange(UUID journalId, UUID outgoingId, String reason) {
        Objects.requireNonNull(journalId, "journalId");
        Objects.requireNonNull(outgoingId, "outgoingId");
        String message = reason == null || reason.isBlank() ? "exchange cancelled" : reason;
        return database.inTransaction(connection -> {
            JournalEntry journal = requireJournal(connection, journalId);
            if (journal.operationType() != JournalOperationType.EXCHANGE
                    || journal.state() != JournalState.PREPARED
                    || journal.sourceSlot() == null) {
                throw new ExchangeRejectedException(ExchangeStatus.REJECTED_INVALID,
                        "Journal " + journalId + " is not a prepared exchange");
            }
            int slot = journal.sourceSlot();
            validateSlot(slot);
            CenterRecord center = findCenterById(connection, journal.centerId())
                    .orElseThrow(() -> new ExchangeRejectedException(ExchangeStatus.REJECTED_CENTER_NOT_READY,
                            "Center not found for exchange rollback: " + journal.centerId()));
            if (center.status() != CenterStatus.ACTIVE) {
                throw new ExchangeRejectedException(ExchangeStatus.REJECTED_CENTER_NOT_READY,
                        "Center is not active for exchange rollback: " + journal.centerId());
            }
            if (findDiscAt(connection, journal.centerId(), slot).isPresent()
                    || isSlotReserved(connection, journal.centerId(), slot, journalId)) {
                throw new ExchangeRejectedException(ExchangeStatus.REJECTED_SLOT_OCCUPIED,
                        "Center slot " + slot + " is occupied or reserved during exchange rollback");
            }
            JournalItem outgoing = null;
            for (JournalItem item : journal.items()) {
                if (item.itemId().equals(outgoingId)) {
                    outgoing = item;
                    break;
                }
            }
            if (outgoing == null) {
                throw new ExchangeRejectedException(ExchangeStatus.REJECTED_INVALID,
                        "Exchange journal " + journalId + " has no outgoing item " + outgoingId);
            }
            if (findDiscById(connection, outgoing.itemId()).isPresent()) {
                throw new ExchangeRejectedException(ExchangeStatus.REJECTED_BLOCKED,
                        "Disc " + outgoing.itemId() + " already exists during exchange rollback");
            }
            long now = System.currentTimeMillis();
            insertDisc(connection, outgoing.itemId(), journal.centerId(), slot, outgoing.itemData(), now);
            bumpCenterVersion(connection, journal.centerId(), now);
            try (PreparedStatement unretire = connection.prepareStatement("""
                    DELETE FROM retired_items WHERE item_id = ? AND journal_id = ?""")) {
                unretire.setString(1, outgoing.itemId().toString());
                unretire.setString(2, journalId.toString());
                unretire.executeUpdate();
            }
            updateJournalState(connection, journalId, JournalState.ABORTED, message, now);
            return loadJournal(connection, journalId)
                    .orElseThrow(() -> new MusicCenterStorageException("Journal " + journalId + " not found"));
        });
    }

    public JournalEntry completeDeposit(UUID journalId) {
        Objects.requireNonNull(journalId, "journalId");
        return database.inTransaction(connection -> {
            JournalEntry journal = requireJournal(connection, journalId);
            if (journal.operationType() != JournalOperationType.DEPOSIT
                    || journal.state() != JournalState.PREPARED) {
                throw new ExchangeRejectedException(ExchangeStatus.REJECTED_INVALID,
                        "Journal " + journalId + " is not a prepared deposit");
            }
            if (journal.items().size() != 1) {
                throw new ExchangeRejectedException(ExchangeStatus.REJECTED_INVALID,
                        "Deposit journal " + journalId + " must contain one item");
            }
            JournalItem item = journal.items().getFirst();
            if (item.slot() == null) {
                throw new ExchangeRejectedException(ExchangeStatus.REJECTED_INVALID,
                        "Deposit item has no target slot");
            }
            CenterRecord center = findCenterById(connection, journal.centerId())
                    .orElseThrow(() -> new ExchangeRejectedException(ExchangeStatus.REJECTED_NOT_FOUND,
                            "Center not found: " + journal.centerId()));
            if (center.status() != CenterStatus.ACTIVE) {
                throw new ExchangeRejectedException(ExchangeStatus.REJECTED_CENTER_NOT_READY,
                        "Center is not active: " + journal.centerId());
            }
            if (journal.targetSlot() == null || !journal.targetSlot().equals(item.slot())) {
                throw new ExchangeRejectedException(ExchangeStatus.REJECTED_INVALID,
                        "Deposit journal " + journalId + " slot does not match its item");
            }
            if (findDiscAt(connection, journal.centerId(), item.slot()).isPresent()
                    || isSlotReserved(connection, journal.centerId(), item.slot(), journalId)) {
                throw new ExchangeRejectedException(ExchangeStatus.REJECTED_SLOT_OCCUPIED,
                        "Center slot " + item.slot() + " is occupied or reserved");
            }
            if (isBlocked(connection, item.itemId()) || isRetired(connection, item.itemId())) {
                throw new ExchangeRejectedException(ExchangeStatus.REJECTED_BLOCKED,
                        "Item is blocked: " + item.itemId());
            }
            long now = System.currentTimeMillis();
            insertDisc(connection, item.itemId(), journal.centerId(), item.slot(), item.itemData(), now);
            bumpCenterVersion(connection, journal.centerId(), now);
            updateJournalState(connection, journalId, JournalState.COMMITTED, null, now);
            return loadJournal(connection, journalId)
                    .orElseThrow(() -> new MusicCenterStorageException("Journal " + journalId + " not found"));
        });
    }

    public JournalEntry prepareWithdraw(UUID centerId, UUID playerId, int slot) {
        Objects.requireNonNull(centerId, "centerId");
        Objects.requireNonNull(playerId, "playerId");
        validateSlot(slot);
        return database.inTransaction(connection -> {
            CenterRecord center = findCenterById(connection, centerId)
                    .orElseThrow(() -> new ExchangeRejectedException(ExchangeStatus.REJECTED_NOT_FOUND,
                            "Center not found: " + centerId));
            if (center.status() != CenterStatus.ACTIVE) {
                throw new ExchangeRejectedException(ExchangeStatus.REJECTED_CENTER_NOT_READY,
                        "Center is not active: " + centerId);
            }
            if (isSlotReserved(connection, centerId, slot, null)) {
                throw new ExchangeRejectedException(ExchangeStatus.REJECTED_SLOT_OCCUPIED,
                        "Center slot " + slot + " is already reserved");
            }
            DiscRecord disc = findDiscAt(connection, centerId, slot)
                    .orElseThrow(() -> new ExchangeRejectedException(ExchangeStatus.REJECTED_NOT_FOUND,
                            "Disc not found in slot " + slot));
            if (isBlocked(connection, disc.id())) {
                throw new ExchangeRejectedException(ExchangeStatus.REJECTED_BLOCKED,
                        "Disc is blocked: " + disc.id());
            }
            if (isRetired(connection, disc.id())) {
                throw new ExchangeRejectedException(ExchangeStatus.REJECTED_RETIRED,
                        "Disc is retired: " + disc.id());
            }
            UUID journalId = UUID.randomUUID();
            long now = System.currentTimeMillis();
            insertJournal(connection, journalId, JournalOperationType.WITHDRAW, JournalState.PREPARED,
                    centerId, playerId, slot, null, null, now);
            insertJournalItem(connection, journalId, disc.id(), slot, disc.itemData());
            try (PreparedStatement retire = connection.prepareStatement("""
                    INSERT INTO retired_items (item_id, journal_id, reason, created_at)
                    VALUES (?, ?, 'withdraw', ?)""")) {
                retire.setString(1, disc.id().toString());
                retire.setString(2, journalId.toString());
                retire.setLong(3, now);
                retire.executeUpdate();
            }
            try (PreparedStatement delete = connection.prepareStatement("""
                    DELETE FROM music_discs WHERE id = ?""")) {
                delete.setString(1, disc.id().toString());
                delete.executeUpdate();
            }
            try (PreparedStatement update = connection.prepareStatement("""
                    UPDATE music_centers
                    SET state_version = state_version + 1,
                        selected_disc_id = CASE WHEN selected_disc_id = ? THEN NULL ELSE selected_disc_id END,
                        updated_at = ?
                    WHERE id = ?""")) {
                update.setString(1, disc.id().toString());
                update.setLong(2, now);
                update.setString(3, centerId.toString());
                update.executeUpdate();
            }
            return loadJournal(connection, journalId)
                    .orElseThrow(() -> new MusicCenterStorageException("Journal " + journalId + " not found"));
        });
    }

    public Optional<JournalEntry> prepareDestroyAt(CenterPosition position, UUID playerId) {
        Objects.requireNonNull(position, "position");
        return database.inTransaction(connection -> {
            Optional<CenterRecord> found = findActiveCenterAt(connection, position);
            if (found.isEmpty()) {
                return Optional.empty();
            }
            return prepareDestroy(connection, found.get(), playerId);
        });
    }

    public Optional<JournalEntry> prepareDestroy(UUID centerId, CenterPosition expectedPosition, UUID playerId) {
        Objects.requireNonNull(centerId, "centerId");
        Objects.requireNonNull(expectedPosition, "expectedPosition");
        return database.inTransaction(connection -> {
            Optional<CenterRecord> found = findCenterById(connection, centerId);
            if (found.isEmpty()) {
                return Optional.empty();
            }
            CenterRecord center = found.get();
            if (!center.position().equals(expectedPosition)) {
                return Optional.empty();
            }
            return prepareDestroy(connection, center, playerId);
        });
    }

    private Optional<JournalEntry> prepareDestroy(Connection connection, CenterRecord center, UUID playerId)
            throws SQLException {
        List<DiscRecord> discs = findDiscs(connection, center.id());
        UUID journalId = UUID.randomUUID();
        long now = System.currentTimeMillis();
        insertJournal(connection, journalId, JournalOperationType.DESTROY, JournalState.PREPARED,
                center.id(), playerId, null, null, null, now);
        for (DiscRecord disc : discs) {
            insertJournalItem(connection, journalId, disc.id(), disc.slot(), disc.itemData());
            try (PreparedStatement retire = connection.prepareStatement("""
                    INSERT INTO retired_items (item_id, journal_id, reason, created_at)
                    VALUES (?, ?, 'destroy', ?)""")) {
                retire.setString(1, disc.id().toString());
                retire.setString(2, journalId.toString());
                retire.setLong(3, now);
                retire.executeUpdate();
            }
        }
        try (PreparedStatement deleteCenter = connection.prepareStatement("""
                DELETE FROM music_centers WHERE id = ?""")) {
            deleteCenter.setString(1, center.id().toString());
            deleteCenter.executeUpdate();
        }
        return loadJournal(connection, journalId);
    }

    public JournalEntry completeOperation(UUID journalId, JournalOperationType expectedType) {
        Objects.requireNonNull(journalId, "journalId");
        Objects.requireNonNull(expectedType, "expectedType");
        return database.inTransaction(connection -> {
            JournalEntry journal = requireJournal(connection, journalId);
            if (journal.operationType() != expectedType) {
                throw new ExchangeRejectedException(ExchangeStatus.REJECTED_INVALID,
                        "Journal " + journalId + " has type " + journal.operationType()
                                + " instead of " + expectedType);
            }
            if (journal.state() != JournalState.PREPARED) {
                throw new ExchangeRejectedException(ExchangeStatus.REJECTED_INVALID,
                        "Journal " + journalId + " is not prepared");
            }
            if (expectedType == JournalOperationType.WITHDRAW && journal.sourceSlot() != null
                    && isSlotReserved(connection, journal.centerId(), journal.sourceSlot(), journalId)) {
                throw new ExchangeRejectedException(ExchangeStatus.REJECTED_SLOT_OCCUPIED,
                        "Center slot " + journal.sourceSlot() + " was reserved by another operation");
            }
            updateJournalState(connection, journalId, JournalState.COMMITTED, null, System.currentTimeMillis());
            return loadJournal(connection, journalId)
                    .orElseThrow(() -> new MusicCenterStorageException("Journal " + journalId + " not found"));
        });
    }

    public JournalEntry rollbackPreparedWithdraw(UUID journalId, String reason) {
        Objects.requireNonNull(journalId, "journalId");
        String message = reason == null || reason.isBlank() ? "withdrawal cancelled" : reason;
        return database.inTransaction(connection -> {
            JournalEntry journal = requireJournal(connection, journalId);
            if (journal.operationType() != JournalOperationType.WITHDRAW
                    || journal.state() != JournalState.PREPARED) {
                throw new ExchangeRejectedException(ExchangeStatus.REJECTED_INVALID,
                        "Journal " + journalId + " is not a prepared withdrawal");
            }
            if (journal.sourceSlot() == null || journal.items().size() != 1) {
                throw new ExchangeRejectedException(ExchangeStatus.REJECTED_INVALID,
                        "Withdrawal journal " + journalId + " has invalid slot or item count");
            }
            CenterRecord center = findCenterById(connection, journal.centerId())
                    .orElseThrow(() -> new ExchangeRejectedException(ExchangeStatus.REJECTED_CENTER_NOT_READY,
                            "Center not found for withdrawal rollback: " + journal.centerId()));
            if (center.status() != CenterStatus.ACTIVE) {
                throw new ExchangeRejectedException(ExchangeStatus.REJECTED_CENTER_NOT_READY,
                        "Center is not active for withdrawal rollback: " + journal.centerId());
            }
            int slot = journal.sourceSlot();
            if (findDiscAt(connection, journal.centerId(), slot).isPresent()
                    || isSlotReserved(connection, journal.centerId(), slot, journalId)) {
                throw new ExchangeRejectedException(ExchangeStatus.REJECTED_SLOT_OCCUPIED,
                        "Center slot " + slot + " is occupied or reserved during withdrawal rollback");
            }
            JournalItem item = journal.items().getFirst();
            if (findDiscById(connection, item.itemId()).isPresent()) {
                throw new ExchangeRejectedException(ExchangeStatus.REJECTED_BLOCKED,
                        "Disc " + item.itemId() + " already exists during withdrawal rollback");
            }
            long now = System.currentTimeMillis();
            insertDisc(connection, item.itemId(), journal.centerId(), slot, item.itemData(), now);
            bumpCenterVersion(connection, journal.centerId(), now);
            try (PreparedStatement unretire = connection.prepareStatement("""
                    DELETE FROM retired_items WHERE item_id = ? AND journal_id = ?""")) {
                unretire.setString(1, item.itemId().toString());
                unretire.setString(2, journalId.toString());
                unretire.executeUpdate();
            }
            updateJournalState(connection, journalId, JournalState.ABORTED, message, now);
            return loadJournal(connection, journalId)
                    .orElseThrow(() -> new MusicCenterStorageException("Journal " + journalId + " not found"));
        });
    }

    public Optional<JournalEntry> markDisputed(UUID journalId, String error) {
        Objects.requireNonNull(journalId, "journalId");
        String reason = error == null || error.isBlank() ? "operation failed" : error;
        return database.inTransaction(connection -> {
            Optional<JournalEntry> found = loadJournal(connection, journalId);
            if (found.isEmpty()) {
                return Optional.empty();
            }
            JournalEntry journal = found.get();
            if (journal.state() == JournalState.COMMITTED
                    || journal.state() == JournalState.CONFIRMED
                    || journal.state() == JournalState.ABORTED) {
                return Optional.of(journal);
            }
            long now = System.currentTimeMillis();
            updateJournalState(connection, journalId, JournalState.DISPUTED, reason, now);
            try (PreparedStatement block = connection.prepareStatement("""
                    INSERT OR IGNORE INTO blocked_items (item_id, journal_id, center_id, reason, created_at)
                    VALUES (?, ?, ?, ?, ?)""")) {
                for (JournalItem item : journal.items()) {
                    block.setString(1, item.itemId().toString());
                    block.setString(2, journalId.toString());
                    block.setString(3, journal.centerId().toString());
                    block.setString(4, reason);
                    block.setLong(5, now);
                    block.executeUpdate();
                }
            }
            return loadJournal(connection, journalId);
        });
    }

    public JournalEntry abortPreparedDeposit(UUID journalId, String reason) {
        Objects.requireNonNull(journalId, "journalId");
        String message = reason == null || reason.isBlank() ? "deposit aborted" : reason;
        return database.inTransaction(connection -> {
            JournalEntry journal = requireJournal(connection, journalId);
            if (journal.operationType() != JournalOperationType.DEPOSIT
                    || journal.state() != JournalState.PREPARED) {
                throw new ExchangeRejectedException(ExchangeStatus.REJECTED_INVALID,
                        "Journal " + journalId + " is not a prepared deposit");
            }
            updateJournalState(connection, journalId, JournalState.ABORTED, message, System.currentTimeMillis());
            return loadJournal(connection, journalId)
                    .orElseThrow(() -> new MusicCenterStorageException("Journal " + journalId + " not found"));
        });
    }

    public JournalEntry confirmDisputed(UUID journalId) {
        Objects.requireNonNull(journalId, "journalId");
        return database.inTransaction(connection -> {
            JournalEntry journal = requireJournal(connection, journalId);
            if (journal.state() != JournalState.DISPUTED) {
                throw new ExchangeRejectedException(ExchangeStatus.REJECTED_INVALID,
                        "Journal " + journalId + " is not disputed");
            }
            long now = System.currentTimeMillis();
            updateJournalState(connection, journalId, JournalState.CONFIRMED, journal.error(), now);
            try (PreparedStatement unblock = connection.prepareStatement("""
                    DELETE FROM blocked_items WHERE journal_id = ?""")) {
                unblock.setString(1, journalId.toString());
                unblock.executeUpdate();
            }
            return loadJournal(connection, journalId)
                    .orElseThrow(() -> new MusicCenterStorageException("Journal " + journalId + " not found"));
        });
    }

    public Optional<JournalEntry> findJournal(UUID journalId) {
        Objects.requireNonNull(journalId, "journalId");
        return database.query(connection -> loadJournal(connection, journalId));
    }

    public List<JournalEntry> findJournalsByState(JournalState state) {
        Objects.requireNonNull(state, "state");
        return database.query(connection -> {
            List<UUID> ids = new ArrayList<>();
            try (PreparedStatement statement = connection.prepareStatement("""
                    SELECT id FROM exchange_journal WHERE state = ? ORDER BY created_at, id""")) {
                statement.setString(1, state.name());
                try (ResultSet resultSet = statement.executeQuery()) {
                    while (resultSet.next()) {
                        ids.add(UUID.fromString(resultSet.getString(1)));
                    }
                }
            }
            List<JournalEntry> entries = new ArrayList<>();
            for (UUID id : ids) {
                loadJournal(connection, id).ifPresent(entries::add);
            }
            return entries;
        });
    }

    public List<JournalItem> findJournalItems(UUID journalId) {
        Objects.requireNonNull(journalId, "journalId");
        return database.query(connection -> findJournalItems(connection, journalId));
    }

    public Set<UUID> blockedItemIds() {
        return database.query(connection -> {
            Set<UUID> blocked = new LinkedHashSet<>();
            try (PreparedStatement statement = connection.prepareStatement("SELECT item_id FROM blocked_items");
                 ResultSet resultSet = statement.executeQuery()) {
                while (resultSet.next()) {
                    blocked.add(UUID.fromString(resultSet.getString(1)));
                }
            }
            return blocked;
        });
    }

    public boolean isBlocked(UUID itemId) {
        Objects.requireNonNull(itemId, "itemId");
        return database.query(connection -> isBlocked(connection, itemId));
    }

    public boolean isRetired(UUID itemId) {
        Objects.requireNonNull(itemId, "itemId");
        return database.query(connection -> isRetired(connection, itemId));
    }

    public Logger logger() {
        return logger;
    }

    private static Optional<CenterRecord> findActiveCenterAt(Connection connection, CenterPosition position)
            throws SQLException {
        try (PreparedStatement statement = connection.prepareStatement("""
                SELECT id, world_id, x, y, z, state_version, shuffle, repeat_mode, selected_disc_id,
                       status, created_at, updated_at
                FROM music_centers
                WHERE status = 'ACTIVE' AND world_id = ? AND x = ? AND y = ? AND z = ?""")) {
            statement.setString(1, position.worldId().toString());
            statement.setInt(2, position.x());
            statement.setInt(3, position.y());
            statement.setInt(4, position.z());
            try (ResultSet resultSet = statement.executeQuery()) {
                return resultSet.next() ? Optional.of(mapCenter(resultSet)) : Optional.empty();
            }
        }
    }

    private static Optional<CenterRecord> findCenterById(Connection connection, UUID centerId) throws SQLException {
        try (PreparedStatement statement = connection.prepareStatement("""
                SELECT id, world_id, x, y, z, state_version, shuffle, repeat_mode, selected_disc_id,
                       status, created_at, updated_at
                FROM music_centers WHERE id = ?""")) {
            statement.setString(1, centerId.toString());
            try (ResultSet resultSet = statement.executeQuery()) {
                return resultSet.next() ? Optional.of(mapCenter(resultSet)) : Optional.empty();
            }
        }
    }

    private static List<DiscRecord> findDiscs(Connection connection, UUID centerId) throws SQLException {
        List<DiscRecord> discs = new ArrayList<>();
        try (PreparedStatement statement = connection.prepareStatement("""
                SELECT id, center_id, slot, item_data, created_at, updated_at
                FROM music_discs WHERE center_id = ? ORDER BY slot""")) {
            statement.setString(1, centerId.toString());
            try (ResultSet resultSet = statement.executeQuery()) {
                while (resultSet.next()) {
                    discs.add(mapDisc(resultSet));
                }
            }
        }
        return discs;
    }

    private static Optional<DiscRecord> findDiscAt(Connection connection, UUID centerId, int slot)
            throws SQLException {
        try (PreparedStatement statement = connection.prepareStatement("""
                SELECT id, center_id, slot, item_data, created_at, updated_at
                FROM music_discs WHERE center_id = ? AND slot = ?""")) {
            statement.setString(1, centerId.toString());
            statement.setInt(2, slot);
            try (ResultSet resultSet = statement.executeQuery()) {
                return resultSet.next() ? Optional.of(mapDisc(resultSet)) : Optional.empty();
            }
        }
    }

    private static Optional<DiscRecord> findDiscById(Connection connection, UUID discId) throws SQLException {
        try (PreparedStatement statement = connection.prepareStatement("""
                SELECT id, center_id, slot, item_data, created_at, updated_at
                FROM music_discs WHERE id = ?""")) {
            statement.setString(1, discId.toString());
            try (ResultSet resultSet = statement.executeQuery()) {
                return resultSet.next() ? Optional.of(mapDisc(resultSet)) : Optional.empty();
            }
        }
    }

    private static Optional<JournalEntry> loadJournal(Connection connection, UUID journalId) throws SQLException {
        try (PreparedStatement statement = connection.prepareStatement("""
                SELECT id, operation_type, state, center_id, player_id, source_slot, target_slot,
                       error, created_at, updated_at
                FROM exchange_journal WHERE id = ?""")) {
            statement.setString(1, journalId.toString());
            try (ResultSet resultSet = statement.executeQuery()) {
                if (!resultSet.next()) {
                    return Optional.empty();
                }
                List<JournalItem> items = findJournalItems(connection, journalId);
                return Optional.of(new JournalEntry(
                        UUID.fromString(resultSet.getString("id")),
                        JournalOperationType.valueOf(resultSet.getString("operation_type")),
                        JournalState.fromDatabase(resultSet.getString("state")),
                        UUID.fromString(resultSet.getString("center_id")),
                        optionalUuid(resultSet.getString("player_id")),
                        nullableInt(resultSet, "source_slot"),
                        nullableInt(resultSet, "target_slot"),
                        resultSet.getString("error"),
                        resultSet.getLong("created_at"),
                        resultSet.getLong("updated_at"),
                        items));
            }
        }
    }

    private static List<JournalItem> findJournalItems(Connection connection, UUID journalId) throws SQLException {
        List<JournalItem> items = new ArrayList<>();
        try (PreparedStatement statement = connection.prepareStatement("""
                SELECT item_id, slot, item_data FROM exchange_journal_items
                WHERE journal_id = ? ORDER BY slot, item_id""")) {
            statement.setString(1, journalId.toString());
            try (ResultSet resultSet = statement.executeQuery()) {
                while (resultSet.next()) {
                    items.add(new JournalItem(
                            UUID.fromString(resultSet.getString("item_id")),
                            nullableInt(resultSet, "slot"),
                            resultSet.getBytes("item_data")));
                }
            }
        }
        return items;
    }

    private static JournalEntry requireJournal(Connection connection, UUID journalId) throws SQLException {
        return loadJournal(connection, journalId)
                .orElseThrow(() -> new ExchangeRejectedException(ExchangeStatus.REJECTED_NOT_FOUND,
                        "Journal not found: " + journalId));
    }

    private static void insertJournal(Connection connection, UUID journalId, JournalOperationType type,
                                      JournalState state, UUID centerId, UUID playerId, Integer sourceSlot,
                                      Integer targetSlot, String error, long now) throws SQLException {
        try (PreparedStatement statement = connection.prepareStatement("""
                INSERT INTO exchange_journal (
                    id, operation_type, state, center_id, player_id, source_slot, target_slot,
                    error, created_at, updated_at
                ) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?)""")) {
            statement.setString(1, journalId.toString());
            statement.setString(2, type.name());
            statement.setString(3, state.name());
            statement.setString(4, centerId.toString());
            if (playerId == null) {
                statement.setNull(5, Types.VARCHAR);
            } else {
                statement.setString(5, playerId.toString());
            }
            if (sourceSlot == null) {
                statement.setNull(6, Types.INTEGER);
            } else {
                statement.setInt(6, sourceSlot);
            }
            if (targetSlot == null) {
                statement.setNull(7, Types.INTEGER);
            } else {
                statement.setInt(7, targetSlot);
            }
            if (error == null) {
                statement.setNull(8, Types.VARCHAR);
            } else {
                statement.setString(8, error);
            }
            statement.setLong(9, now);
            statement.setLong(10, now);
            statement.executeUpdate();
        }
    }

    private static void insertJournalItem(Connection connection, UUID journalId, UUID itemId, Integer slot,
                                          byte[] itemData) throws SQLException {
        try (PreparedStatement statement = connection.prepareStatement("""
                INSERT INTO exchange_journal_items (journal_id, item_id, slot, item_data)
                VALUES (?, ?, ?, ?)""")) {
            statement.setString(1, journalId.toString());
            statement.setString(2, itemId.toString());
            if (slot == null) {
                statement.setNull(3, Types.INTEGER);
            } else {
                statement.setInt(3, slot);
            }
            statement.setBytes(4, itemData);
            statement.executeUpdate();
        }
    }

    private static void deleteDisc(Connection connection, UUID discId) throws SQLException {
        try (PreparedStatement statement = connection.prepareStatement("DELETE FROM music_discs WHERE id = ?")) {
            statement.setString(1, discId.toString());
            statement.executeUpdate();
        }
    }

    private static void insertDiscPreservingCreatedAt(Connection connection, UUID discId, UUID centerId, int slot,
                                                      byte[] data, long createdAt, long updatedAt) throws SQLException {
        try (PreparedStatement statement = connection.prepareStatement("""
                INSERT INTO music_discs (id, center_id, slot, item_data, created_at, updated_at)
                VALUES (?, ?, ?, ?, ?, ?)""")) {
            statement.setString(1, discId.toString());
            statement.setString(2, centerId.toString());
            statement.setInt(3, slot);
            statement.setBytes(4, data);
            statement.setLong(5, createdAt);
            statement.setLong(6, updatedAt);
            statement.executeUpdate();
        }
    }

    private static void insertDisc(Connection connection, UUID discId, UUID centerId, int slot, byte[] data,
                                   long now) throws SQLException {
        try (PreparedStatement statement = connection.prepareStatement("""
                INSERT INTO music_discs (id, center_id, slot, item_data, created_at, updated_at)
                VALUES (?, ?, ?, ?, ?, ?)""")) {
            statement.setString(1, discId.toString());
            statement.setString(2, centerId.toString());
            statement.setInt(3, slot);
            statement.setBytes(4, data);
            statement.setLong(5, now);
            statement.setLong(6, now);
            statement.executeUpdate();
        }
    }

    private static void bumpCenterVersion(Connection connection, UUID centerId, long now) throws SQLException {
        try (PreparedStatement statement = connection.prepareStatement("""
                UPDATE music_centers SET state_version = state_version + 1, updated_at = ?
                WHERE id = ?""")) {
            statement.setLong(1, now);
            statement.setString(2, centerId.toString());
            statement.executeUpdate();
        }
    }

    private static void updateJournalState(Connection connection, UUID journalId, JournalState state,
                                           String error, long now) throws SQLException {
        try (PreparedStatement statement = connection.prepareStatement("""
                UPDATE exchange_journal SET state = ?, error = ?, updated_at = ? WHERE id = ?""")) {
            statement.setString(1, state.name());
            if (error == null) {
                statement.setNull(2, Types.VARCHAR);
            } else {
                statement.setString(2, error);
            }
            statement.setLong(3, now);
            statement.setString(4, journalId.toString());
            statement.executeUpdate();
        }
    }

    private static boolean isSlotReserved(Connection connection, UUID centerId, int slot,
                                           UUID excludingJournalId) throws SQLException {
        String sql = """
                SELECT 1 FROM exchange_journal
                WHERE center_id = ? AND state = 'PREPARED'
                  AND ((operation_type IN ('DEPOSIT', 'EXCHANGE') AND target_slot = ?)
                    OR (operation_type IN ('WITHDRAW', 'EXCHANGE') AND source_slot = ?))"""
                + (excludingJournalId == null ? "" : " AND id <> ?");
        try (PreparedStatement statement = connection.prepareStatement(sql)) {
            statement.setString(1, centerId.toString());
            statement.setInt(2, slot);
            statement.setInt(3, slot);
            if (excludingJournalId != null) {
                statement.setString(4, excludingJournalId.toString());
            }
            try (ResultSet resultSet = statement.executeQuery()) {
                return resultSet.next();
            }
        }
    }

    private static boolean isSlotReservedExcluding(Connection connection, UUID centerId, int slot,
                                                   Set<UUID> excludedJournalIds) throws SQLException {
        String sql = """
                SELECT id FROM exchange_journal
                WHERE center_id = ? AND state = 'PREPARED'
                  AND ((operation_type IN ('DEPOSIT', 'EXCHANGE') AND target_slot = ?)
                    OR (operation_type IN ('WITHDRAW', 'EXCHANGE') AND source_slot = ?))""";
        try (PreparedStatement statement = connection.prepareStatement(sql)) {
            statement.setString(1, centerId.toString());
            statement.setInt(2, slot);
            statement.setInt(3, slot);
            try (ResultSet resultSet = statement.executeQuery()) {
                while (resultSet.next()) {
                    UUID journalId = UUID.fromString(resultSet.getString(1));
                    if (!excludedJournalIds.contains(journalId)) {
                        return true;
                    }
                }
                return false;
            }
        }
    }

    private static boolean hasNonDepositReservationExcluding(Connection connection, UUID centerId, int slot,
                                                             UUID excludedJournalId) throws SQLException {
        try (PreparedStatement statement = connection.prepareStatement("""
                SELECT 1 FROM exchange_journal
                WHERE center_id = ? AND state = 'PREPARED' AND id <> ?
                  AND operation_type IN ('WITHDRAW', 'EXCHANGE')
                  AND source_slot = ?""")) {
            statement.setString(1, centerId.toString());
            statement.setString(2, excludedJournalId.toString());
            statement.setInt(3, slot);
            try (ResultSet resultSet = statement.executeQuery()) {
                return resultSet.next();
            }
        }
    }

    private static boolean isBlocked(Connection connection, UUID itemId) throws SQLException {
        try (PreparedStatement statement = connection.prepareStatement("""
                SELECT 1 FROM blocked_items WHERE item_id = ?""")) {
            statement.setString(1, itemId.toString());
            try (ResultSet resultSet = statement.executeQuery()) {
                return resultSet.next();
            }
        }
    }

    private static boolean isRetired(Connection connection, UUID itemId) throws SQLException {
        try (PreparedStatement statement = connection.prepareStatement("""
                SELECT 1 FROM retired_items WHERE item_id = ?""")) {
            statement.setString(1, itemId.toString());
            try (ResultSet resultSet = statement.executeQuery()) {
                return resultSet.next();
            }
        }
    }

    private static CenterRecord mapCenter(ResultSet resultSet) throws SQLException {
        return new CenterRecord(
                UUID.fromString(resultSet.getString("id")),
                new CenterPosition(
                        UUID.fromString(resultSet.getString("world_id")),
                        resultSet.getInt("x"),
                        resultSet.getInt("y"),
                        resultSet.getInt("z")),
                resultSet.getLong("state_version"),
                resultSet.getInt("shuffle") != 0,
                RepeatMode.fromDatabase(resultSet.getString("repeat_mode")),
                optionalUuid(resultSet.getString("selected_disc_id")),
                CenterStatus.fromDatabase(resultSet.getString("status")),
                resultSet.getLong("created_at"),
                resultSet.getLong("updated_at"));
    }

    private static DiscRecord mapDisc(ResultSet resultSet) throws SQLException {
        return new DiscRecord(
                UUID.fromString(resultSet.getString("id")),
                UUID.fromString(resultSet.getString("center_id")),
                resultSet.getInt("slot"),
                resultSet.getBytes("item_data"),
                resultSet.getLong("created_at"),
                resultSet.getLong("updated_at"));
    }

    private static UUID optionalUuid(String value) {
        return value == null ? null : UUID.fromString(value);
    }

    private static Integer nullableInt(ResultSet resultSet, String column) throws SQLException {
        int value = resultSet.getInt(column);
        return resultSet.wasNull() ? null : value;
    }

    private static void validateSlot(int slot) {
        if (slot < 0 || slot >= SLOT_COUNT) {
            throw new ExchangeRejectedException(ExchangeStatus.REJECTED_INVALID,
                    "Slot out of range: " + slot);
        }
    }
}
