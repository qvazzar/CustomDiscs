package me.Navoei.customdiscsplugin.musiccenter;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.List;
import java.util.UUID;
import java.util.logging.Level;
import java.util.logging.Logger;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class MusicCenterRepositoryTest {

    @TempDir
    Path tempDir;

    private Logger logger;
    private MusicCenterDatabase database;
    private MusicCenterRepository repository;
    private MusicCenterLibrary library;
    private MusicCenterExchangeService exchange;

    @BeforeEach
    void setUp() {
        logger = Logger.getLogger("musiccenter-repository-test-" + UUID.randomUUID());
        logger.setUseParentHandlers(false);
        logger.setLevel(Level.OFF);
        database = MusicCenterDatabase.open(tempDir.resolve("center.db"), logger);
        repository = new MusicCenterRepository(database, logger);
        library = new MusicCenterLibrary(repository, logger);
        exchange = new MusicCenterExchangeService(repository, library, logger);
    }

    @AfterEach
    void tearDown() {
        database.close();
    }

    @Test
    void centeredPosition_uniqueActiveAndNewBlockDoesNotInherit() {
        CenterPosition position = new CenterPosition(UUID.randomUUID(), 10, 64, -20);
        CenterSession first = library.createNewCenter(position);
        assertTrue(first.isReady());
        UUID firstId = first.center().id();
        ExchangeResult deposited = deposit(firstId, "alpha".getBytes(StandardCharsets.UTF_8), 0);
        assertTrue(deposited.isSuccess());
        UUID discId = deposited.operation().items().getFirst().itemId();

        CenterSession replacement = library.createNewCenter(position);

        assertTrue(replacement.isReady());
        assertNotEquals(firstId, replacement.center().id());
        assertTrue(replacement.discs().isEmpty());

        CenterRecord detached = repository.findCenterById(firstId).orElseThrow();
        assertEquals(CenterStatus.DETACHED, detached.status());
        List<DiscRecord> preserved = repository.findDiscs(firstId);
        assertEquals(1, preserved.size());
        assertEquals(discId, preserved.getFirst().id());
        assertEquals(0, repository.findActiveCentersInChunk(position.worldId(),
                position.chunkX(), position.chunkZ()).stream()
                .filter(record -> record.id().equals(firstId)).count());
    }

    @Test
    void deposit_sameSongBytes_producesDifferentDiscIds() {
        UUID centerId = library.createNewCenter(
                new CenterPosition(UUID.randomUUID(), 0, 64, 0)).center().id();
        byte[] sameSong = "same-song".getBytes(StandardCharsets.UTF_8);

        ExchangeResult first = deposit(centerId, sameSong, 0);
        ExchangeResult second = deposit(centerId, sameSong, 1);

        assertTrue(first.isSuccess());
        assertTrue(second.isSuccess());
        assertNotEquals(first.operation().items().getFirst().itemId(),
                second.operation().items().getFirst().itemId());
        List<DiscRecord> discs = repository.findDiscs(centerId);
        assertEquals(2, discs.size());
        assertArrayEquals(sameSong, discs.get(0).itemData());
        assertArrayEquals(sameSong, discs.get(1).itemData());
    }

    @Test
    void deposit_slotBounds_acceptsZeroAnd35AndRejectsOthers() {
        UUID centerId = library.createNewCenter(
                new CenterPosition(UUID.randomUUID(), 0, 64, 0)).center().id();

        assertTrue(deposit(centerId, bytes("zero"), 0).isSuccess());
        assertTrue(deposit(centerId, bytes("last"), 35).isSuccess());
        assertEquals(ExchangeStatus.REJECTED_INVALID,
                exchange.prepareDeposit(centerId, UUID.randomUUID(), -1, bytes("neg")).status());
        assertEquals(ExchangeStatus.REJECTED_INVALID,
                exchange.prepareDeposit(centerId, UUID.randomUUID(), 36, bytes("out")).status());
    }

    @Test
    void saveCenterSettings_staleVersion_doesNotOverwriteNewerState() {
        CenterSession session = library.createNewCenter(
                new CenterPosition(UUID.randomUUID(), 0, 64, 0));
        UUID centerId = session.center().id();
        ExchangeResult deposited = deposit(centerId, bytes("disc"), 0);
        UUID discId = deposited.operation().items().getFirst().itemId();
        long expectedVersion = repository.findCenterById(centerId).orElseThrow().stateVersion();

        CenterRecord saved = repository.saveCenterSettings(centerId, expectedVersion, true,
                RepeatMode.QUEUE, discId);
        assertEquals(expectedVersion + 1, saved.stateVersion());
        assertTrue(saved.shuffle());
        assertEquals(RepeatMode.QUEUE, saved.repeatMode());
        assertEquals(discId, saved.selectedDiscId());

        assertThrows(StaleStateException.class,
                () -> repository.saveCenterSettings(centerId, expectedVersion, false, RepeatMode.ONE, null));
        CenterRecord reloaded = repository.findCenterById(centerId).orElseThrow();
        assertEquals(expectedVersion + 1, reloaded.stateVersion());
        assertTrue(reloaded.shuffle());
        assertEquals(RepeatMode.QUEUE, reloaded.repeatMode());
        assertEquals(discId, reloaded.selectedDiscId());
    }

    @Test
    void load_corruptedDiscBytes_marksFailedAndBlocksMutations() {
        CenterPosition position = new CenterPosition(UUID.randomUUID(), 0, 64, 0);
        CenterSession session = library.createNewCenter(position);
        UUID centerId = session.center().id();
        ExchangeResult deposited = deposit(centerId, bytes("valid"), 0);
        assertTrue(deposited.isSuccess());
        UUID discId = deposited.operation().items().getFirst().itemId();

        database.inTransaction(connection -> {
            try (var statement = connection.prepareStatement(
                    "UPDATE music_discs SET item_data = X'' WHERE id = ?")) {
                statement.setString(1, discId.toString());
                statement.executeUpdate();
            }
        });

        CenterSession failed = library.refresh(centerId).orElseThrow();
        assertEquals(CenterLoadState.FAILED, failed.state());
        assertFalse(failed.isMutable());
        assertFalse(library.isMutable(centerId));
        assertEquals(1, repository.findDiscs(centerId).size());

        ExchangeResult result = exchange.prepareDeposit(centerId, UUID.randomUUID(), 1, bytes("next"));
        assertEquals(ExchangeStatus.REJECTED_CENTER_NOT_READY, result.status());
    }

    @Test
    void load_readError_keepsPreviousSnapshotAndDoesNotBecomeEmptyReady() {
        CenterPosition position = new CenterPosition(UUID.randomUUID(), 0, 64, 0);
        CenterSession session = library.createNewCenter(position);
        UUID centerId = session.center().id();
        deposit(centerId, bytes("kept"), 0);
        CenterSession ready = library.load(position);
        assertEquals(CenterLoadState.READY, ready.state());
        assertEquals(1, ready.discs().size());

        database.inTransaction(connection -> {
            try (var statement = connection.prepareStatement(
                    "UPDATE music_discs SET item_data = X'' WHERE center_id = ?")) {
                statement.setString(1, centerId.toString());
                statement.executeUpdate();
            }
        });
        CenterSession failed = library.load(position);

        assertEquals(CenterLoadState.FAILED, failed.state());
        assertEquals(1, failed.discs().size());
        assertEquals(ExchangeStatus.REJECTED_CENTER_NOT_READY,
                exchange.beginWithdraw(centerId, UUID.randomUUID(), 0).status());
    }

    @Test
    void replaceCenter_newInstanceAfterDatabaseFailure_doesNotExposeOldLibrary() {
        CenterPosition position = new CenterPosition(UUID.randomUUID(), 0, 64, 0);
        CenterSession oldSession = library.createNewCenter(position);
        UUID oldId = oldSession.center().id();
        ExchangeResult deposited = deposit(oldId, bytes("old-content"), 0);
        assertTrue(deposited.isSuccess());
        UUID oldDisc = deposited.operation().items().getFirst().itemId();
        UUID newInstanceId = UUID.randomUUID();

        database.close();
        library.beginLoading(position, newInstanceId);
        CenterSession failed = library.prepareForInstance(position, newInstanceId);
        assertEquals(CenterLoadState.FAILED, failed.state());
        assertTrue(failed.discs().isEmpty());
        assertTrue(failed.center() == null || !failed.center().id().equals(oldId));
        library.publishLoaded(position, newInstanceId, failed);
        CenterSession cached = library.findByPosition(position).orElseThrow();
        assertEquals(CenterLoadState.FAILED, cached.state());
        assertTrue(cached.discs().isEmpty());

        database = MusicCenterDatabase.open(tempDir.resolve("center.db"), logger);
        repository = new MusicCenterRepository(database, logger);
        library = new MusicCenterLibrary(repository, logger);
        exchange = new MusicCenterExchangeService(repository, library, logger);
        CenterRecord stillOld = repository.findActiveCenterAt(position).orElseThrow();
        assertEquals(oldId, stillOld.id());

        CenterSession replacement = library.prepareForInstance(position, newInstanceId);
        assertEquals(CenterLoadState.READY, replacement.state());
        assertEquals(newInstanceId, replacement.center().id());
        assertTrue(replacement.discs().isEmpty());
        CenterRecord oldRecord = repository.findCenterById(oldId).orElseThrow();
        assertEquals(CenterStatus.DETACHED, oldRecord.status());
        assertEquals(1, repository.findDiscs(oldId).size());
        assertEquals(oldDisc, repository.findDiscs(oldId).getFirst().id());
        assertEquals(1, repository.findActiveCentersInChunk(position.worldId(),
                position.chunkX(), position.chunkZ()).size());

        library.publishLoaded(position, newInstanceId, replacement);
        CenterSession stale = new CenterSession(position, oldRecord, repository.findDiscs(oldId),
                CenterLoadState.READY, null);
        library.publishLoaded(position, oldId, stale);
        assertEquals(newInstanceId, library.findByPosition(position).orElseThrow().center().id());
        assertTrue(library.findById(oldId).isEmpty());
    }

    @Test
    void open_database_usesFullSynchronousMode() {
        int synchronous = database.query(connection -> {
            try (var statement = connection.createStatement();
                 var resultSet = statement.executeQuery("PRAGMA synchronous")) {
                return resultSet.next() ? resultSet.getInt(1) : -1;
            }
        });
        assertEquals(2, synchronous);
    }

    @Test
    void refresh_afterSessionRemoved_returnsEmptyWithoutPublishing() {
        CenterPosition position = new CenterPosition(UUID.randomUUID(), 0, 64, 0);
        CenterSession center = library.createNewCenter(position);
        UUID centerId = center.center().id();
        deposit(centerId, bytes("content"), 0);

        library.removeAt(position);
        assertTrue(library.findByPosition(position).isEmpty());
        assertTrue(library.findById(centerId).isEmpty());

        assertTrue(library.refresh(centerId).isEmpty());
        assertTrue(library.findByPosition(position).isEmpty());
        assertTrue(library.findById(centerId).isEmpty());
    }

    @Test
    void refresh_afterReplacement_doesNotPublishOrEvictNewInstance() {
        CenterPosition position = new CenterPosition(UUID.randomUUID(), 0, 64, 0);
        CenterSession oldCenter = library.createNewCenter(position);
        UUID oldId = oldCenter.center().id();
        deposit(oldId, bytes("old"), 0);

        UUID newId = UUID.randomUUID();
        library.beginLoading(position, newId);
        CenterSession replacement = library.prepareForInstance(position, newId);
        assertEquals(CenterLoadState.READY, replacement.state());
        library.publishLoaded(position, newId, replacement);

        assertTrue(library.refresh(oldId).isEmpty());
        CenterSession current = library.findByPosition(position).orElseThrow();
        assertEquals(newId, current.center().id());
        assertTrue(current.discs().isEmpty());
        assertTrue(library.findById(oldId).isEmpty());
        assertEquals(CenterStatus.DETACHED, repository.findCenterById(oldId).orElseThrow().status());
    }

    @Test
    void recoveryAfterSessionRemoved_doesNotPublishReadyFromDatabase() {
        CenterPosition position = new CenterPosition(UUID.randomUUID(), 0, 64, 0);
        CenterSession center = library.createNewCenter(position);
        UUID centerId = center.center().id();
        ExchangeResult deposited = deposit(centerId, bytes("kept"), 0);
        assertTrue(deposited.isSuccess());
        ExchangeResult prepared = exchange.prepareDeposit(centerId, UUID.randomUUID(), 1, bytes("pending"));
        assertTrue(prepared.isSuccess());

        library.removeAt(position);
        List<JournalEntry> recovered = exchange.recoverInterruptedOperations();
        assertEquals(1, recovered.size());
        assertEquals(JournalState.DISPUTED, recovered.getFirst().state());
        assertTrue(library.findByPosition(position).isEmpty());
        assertTrue(library.findById(centerId).isEmpty());

        library.beginLoading(position, centerId);
        CenterSession loaded = library.prepareForInstance(position, centerId);
        CenterSession validated = library.validateSession(loaded,
                data -> data.length > 0);
        assertEquals(CenterLoadState.READY, validated.state());
        assertEquals(1, validated.discs().size());
        library.publishLoaded(position, centerId, validated);
        assertEquals(CenterLoadState.READY, library.findById(centerId).orElseThrow().state());
    }

    @Test
    void moveDisc_toEmptySlot_movesDiscAndPreservesData() {
        CenterPosition position = new CenterPosition(UUID.randomUUID(), 0, 64, 0);
        UUID centerId = library.createNewCenter(position).center().id();
        ExchangeResult deposited = deposit(centerId, bytes("alpha"), 5);
        assertTrue(deposited.isSuccess());
        UUID discId = deposited.operation().items().getFirst().itemId();
        long version = repository.findCenterById(centerId).orElseThrow().stateVersion();

        ExchangeResult moved = exchange.moveDisc(centerId, version, 5, 2);

        assertTrue(moved.isSuccess(), moved.message());
        List<DiscRecord> discs = repository.findDiscs(centerId);
        assertEquals(1, discs.size());
        DiscRecord disc = discs.getFirst();
        assertEquals(discId, disc.id());
        assertEquals(2, disc.slot());
        assertArrayEquals(bytes("alpha"), disc.itemData());
        CenterRecord center = repository.findCenterById(centerId).orElseThrow();
        assertEquals(version + 1, center.stateVersion());
        CenterSession cached = library.findById(centerId).orElseThrow();
        assertTrue(cached.isReady());
        assertEquals(2, cached.discs().getFirst().slot());
    }

    @Test
    void moveDisc_twoOccupiedSlots_swapsAndKeepsSelection() {
        CenterPosition position = new CenterPosition(UUID.randomUUID(), 0, 64, 0);
        UUID centerId = library.createNewCenter(position).center().id();
        ExchangeResult first = deposit(centerId, bytes("first"), 0);
        ExchangeResult second = deposit(centerId, bytes("second"), 3);
        assertTrue(first.isSuccess());
        assertTrue(second.isSuccess());
        UUID firstId = first.operation().items().getFirst().itemId();
        UUID secondId = second.operation().items().getFirst().itemId();
        long version = repository.findCenterById(centerId).orElseThrow().stateVersion();
        repository.saveCenterSettings(centerId, version, true, RepeatMode.QUEUE, secondId);
        long settingsVersion = repository.findCenterById(centerId).orElseThrow().stateVersion();

        ExchangeResult moved = exchange.moveDisc(centerId, settingsVersion, 0, 3);

        assertTrue(moved.isSuccess(), moved.message());
        List<DiscRecord> discs = repository.findDiscs(centerId);
        assertEquals(2, discs.size());
        DiscRecord atZero = repository.findDiscAt(centerId, 0).orElseThrow();
        DiscRecord atThree = repository.findDiscAt(centerId, 3).orElseThrow();
        assertEquals(secondId, atZero.id());
        assertArrayEquals(bytes("second"), atZero.itemData());
        assertEquals(firstId, atThree.id());
        assertArrayEquals(bytes("first"), atThree.itemData());
        CenterRecord center = repository.findCenterById(centerId).orElseThrow();
        assertEquals(settingsVersion + 1, center.stateVersion());
        assertEquals(secondId, center.selectedDiscId());
        assertTrue(center.shuffle());
        assertEquals(RepeatMode.QUEUE, center.repeatMode());
        assertEquals(2, discs.size());
    }

    @Test
    void moveDisc_staleVersion_rejectedWithoutChanges() {
        CenterPosition position = new CenterPosition(UUID.randomUUID(), 0, 64, 0);
        UUID centerId = library.createNewCenter(position).center().id();
        deposit(centerId, bytes("alpha"), 0);
        long version = repository.findCenterById(centerId).orElseThrow().stateVersion();
        ExchangeResult firstMove = exchange.moveDisc(centerId, version, 0, 1);
        assertTrue(firstMove.isSuccess());
        long newVersion = repository.findCenterById(centerId).orElseThrow().stateVersion();

        ExchangeResult stale = exchange.moveDisc(centerId, version, 1, 2);

        assertEquals(ExchangeStatus.REJECTED_STALE, stale.status());
        assertEquals(newVersion, repository.findCenterById(centerId).orElseThrow().stateVersion());
        assertTrue(repository.findDiscAt(centerId, 1).isPresent());
        assertTrue(repository.findDiscAt(centerId, 2).isEmpty());
    }

    @Test
    void moveDisc_reservedTargetSlot_rejected() {
        CenterPosition position = new CenterPosition(UUID.randomUUID(), 0, 64, 0);
        UUID centerId = library.createNewCenter(position).center().id();
        deposit(centerId, bytes("alpha"), 0);
        ExchangeResult pending = exchange.prepareDeposit(centerId, UUID.randomUUID(), 2, bytes("pending"));
        assertTrue(pending.isSuccess());
        long version = repository.findCenterById(centerId).orElseThrow().stateVersion();

        ExchangeResult moved = exchange.moveDisc(centerId, version, 0, 2);

        assertEquals(ExchangeStatus.REJECTED_SLOT_OCCUPIED, moved.status());
        assertTrue(repository.findDiscAt(centerId, 0).isPresent());
        assertTrue(repository.findDiscAt(centerId, 2).isEmpty());
        assertEquals(version, repository.findCenterById(centerId).orElseThrow().stateVersion());
    }

    @Test
    void moveDisc_sameSlot_keepsVersionAndDisc() {
        CenterPosition position = new CenterPosition(UUID.randomUUID(), 0, 64, 0);
        UUID centerId = library.createNewCenter(position).center().id();
        ExchangeResult deposited = deposit(centerId, bytes("alpha"), 4);
        assertTrue(deposited.isSuccess());
        UUID discId = deposited.operation().items().getFirst().itemId();
        long version = repository.findCenterById(centerId).orElseThrow().stateVersion();

        ExchangeResult moved = exchange.moveDisc(centerId, version, 4, 4);

        assertTrue(moved.isSuccess());
        assertEquals(version, repository.findCenterById(centerId).orElseThrow().stateVersion());
        assertEquals(discId, repository.findDiscAt(centerId, 4).orElseThrow().id());
    }

    @Test
    void moveDisc_missingSource_rejected() {
        CenterPosition position = new CenterPosition(UUID.randomUUID(), 0, 64, 0);
        UUID centerId = library.createNewCenter(position).center().id();
        long version = repository.findCenterById(centerId).orElseThrow().stateVersion();

        ExchangeResult moved = exchange.moveDisc(centerId, version, 1, 2);

        assertEquals(ExchangeStatus.REJECTED_NOT_FOUND, moved.status());
        assertEquals(version, repository.findCenterById(centerId).orElseThrow().stateVersion());
    }

    private ExchangeResult deposit(UUID centerId, byte[] data, int slot) {
        ExchangeResult prepared = exchange.prepareDeposit(centerId, UUID.randomUUID(), slot, data);
        if (!prepared.isSuccess()) {
            return prepared;
        }
        return exchange.commitDeposit(prepared.operation().id());
    }

    private static byte[] bytes(String value) {
        return value.getBytes(StandardCharsets.UTF_8);
    }
}
