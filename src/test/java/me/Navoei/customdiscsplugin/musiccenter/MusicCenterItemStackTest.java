package me.Navoei.customdiscsplugin.musiccenter;

import me.Navoei.customdiscsplugin.musiccenter.bukkit.MusicCenterDiscEligibility;
import me.Navoei.customdiscsplugin.musiccenter.bukkit.MusicCenterItemCodec;

import net.kyori.adventure.text.Component;

import org.bukkit.Material;
import org.bukkit.NamespacedKey;
import org.bukkit.inventory.ItemStack;
import org.bukkit.inventory.meta.ItemMeta;
import org.bukkit.persistence.PersistentDataType;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.mockbukkit.mockbukkit.MockBukkit;

import java.nio.file.Path;
import java.util.List;
import java.util.UUID;
import java.util.logging.Level;
import java.util.logging.Logger;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class MusicCenterItemStackTest {

    @TempDir
    Path tempDir;

    private final Logger logger = quietLogger();
    private MusicCenterDatabase database;

    @BeforeEach
    void setUp() {
        MockBukkit.mock();
    }

    @AfterEach
    void tearDown() {
        if (database != null) {
            database.close();
            database = null;
        }
        MockBukkit.unmock();
    }

    @Test
    void codec_customDisc_preservesFullItemStack() {
        ItemStack original = customDisc("custom-song.mp3");

        byte[] encoded = MusicCenterItemCodec.serialize(original);
        ItemStack restored = MusicCenterItemCodec.deserialize(encoded);

        assertEquals(original.getType(), restored.getType());
        assertEquals(original.getAmount(), restored.getAmount());
        assertEquals(original.getItemMeta().displayName(), restored.getItemMeta().displayName());
        assertEquals(original.getItemMeta().lore(), restored.getItemMeta().lore());
        assertEquals("custom-song.mp3", restored.getItemMeta().getPersistentDataContainer()
                .get(new NamespacedKey("customdiscs", "customdisc"), PersistentDataType.STRING));
        assertTrue(original.isSimilar(restored));
    }

    @Test
    void codec_emptyBytes_rejected() {
        assertThrows(IllegalArgumentException.class, () -> MusicCenterItemCodec.deserialize(new byte[0]));
    }

    @Test
    void eligibility_acceptsCustomAndVanillaDiscsAndRejectsOtherItems() {
        ItemStack customDisc = customDisc("song.mp3");
        ItemStack vanillaDisc = new ItemStack(Material.MUSIC_DISC_CAT);
        ItemStack musicCenterBody = new ItemStack(Material.PAPER);
        ItemStack air = new ItemStack(Material.AIR);

        assertTrue(MusicCenterDiscEligibility.isSupportedDisc(customDisc));
        assertTrue(MusicCenterDiscEligibility.isSupportedDisc(vanillaDisc));
        assertFalse(MusicCenterDiscEligibility.isSupportedDisc(musicCenterBody));
        assertFalse(MusicCenterDiscEligibility.isSupportedDisc(air));
        assertFalse(MusicCenterDiscEligibility.isSupportedDisc(null));
    }

    @Test
    void fullItemStack_survivesDepositRestartAndWithdraw() {
        Path databaseFile = tempDir.resolve("items.db");
        CenterPosition position = new CenterPosition(UUID.randomUUID(), 0, 64, 0);
        ItemStack original = customDisc("restart-song.mp3");
        UUID centerId;
        UUID discId;

        database = MusicCenterDatabase.open(databaseFile, logger);
        MusicCenterRepository repository = new MusicCenterRepository(database, logger);
        MusicCenterLibrary library = new MusicCenterLibrary(repository, logger);
        MusicCenterExchangeService exchange = new MusicCenterExchangeService(repository, library, logger);
        centerId = library.load(position).center().id();
        ExchangeResult prepared = exchange.prepareDeposit(centerId, UUID.randomUUID(), 0,
                MusicCenterItemCodec.serialize(original));
        assertTrue(prepared.isSuccess());
        discId = prepared.operation().items().getFirst().itemId();
        assertTrue(exchange.commitDeposit(prepared.operation().id()).isSuccess());
        database.close();
        database = null;

        database = MusicCenterDatabase.open(databaseFile, logger);
        repository = new MusicCenterRepository(database, logger);
        library = new MusicCenterLibrary(repository, logger);
        exchange = new MusicCenterExchangeService(repository, library, logger);
        CenterSession reloaded = library.load(position);
        assertTrue(reloaded.isReady());
        assertEquals(1, reloaded.discs().size());
        assertEquals(discId, reloaded.discs().getFirst().id());

        ExchangeResult withdraw = exchange.beginWithdraw(centerId, UUID.randomUUID(), 0);
        assertTrue(withdraw.isSuccess());
        ItemStack restored = MusicCenterItemCodec.deserialize(withdraw.operation().items().getFirst().itemData());
        assertTrue(original.isSimilar(restored));
        assertEquals(original.getItemMeta().lore(), restored.getItemMeta().lore());
        assertArrayEquals(MusicCenterItemCodec.serialize(original), MusicCenterItemCodec.serialize(restored));
    }

    @Test
    void validateSession_corruptNonEmptyBytes_blocksExchangeWithoutEmptyLibrary() {
        Path databaseFile = tempDir.resolve("corrupt.db");
        CenterPosition position = new CenterPosition(UUID.randomUUID(), 0, 64, 0);
        ItemStack validDisc = customDisc("valid-song.mp3");
        byte[] validBytes = MusicCenterItemCodec.serialize(validDisc);
        byte[] corruptedBytes = new byte[]{1, 2, 3, 4, 5};
        assertThrows(RuntimeException.class, () -> MusicCenterItemCodec.deserialize(corruptedBytes));

        database = MusicCenterDatabase.open(databaseFile, logger);
        MusicCenterRepository repository = new MusicCenterRepository(database, logger);
        MusicCenterLibrary library = new MusicCenterLibrary(repository, logger);
        MusicCenterExchangeService exchange = new MusicCenterExchangeService(repository, library, logger);
        CenterSession center = library.createNewCenter(position);
        UUID centerId = center.center().id();
        ExchangeResult prepared = exchange.prepareDeposit(centerId, UUID.randomUUID(), 0, validBytes);
        assertTrue(prepared.isSuccess());
        UUID discId = prepared.operation().items().getFirst().itemId();
        assertTrue(exchange.commitDeposit(prepared.operation().id()).isSuccess());
        database.inTransaction(connection -> {
            try (var statement = connection.prepareStatement(
                    "UPDATE music_discs SET item_data = ? WHERE id = ?")) {
                statement.setBytes(1, corruptedBytes);
                statement.setString(2, discId.toString());
                statement.executeUpdate();
            }
        });
        library.removeAt(position);

        CenterSession loaded = library.prepareForInstance(position, centerId);
        assertEquals(CenterLoadState.READY, loaded.state());
        CenterSession validated = library.validateSession(loaded, data -> {
            try {
                ItemStack stack = MusicCenterItemCodec.deserialize(data);
                return stack != null && !stack.getType().isAir() && stack.getAmount() > 0;
            } catch (RuntimeException e) {
                return false;
            }
        });
        assertEquals(CenterLoadState.FAILED, validated.state());
        assertEquals(1, validated.discs().size());
        assertNotNull(validated.error());
        library.publishLoaded(position, centerId, validated);
        assertFalse(library.isMutable(centerId));
        ExchangeResult next = exchange.prepareDeposit(centerId, UUID.randomUUID(), 1, validBytes);
        assertEquals(ExchangeStatus.REJECTED_CENTER_NOT_READY, next.status());
        List<DiscRecord> rows = repository.findDiscs(centerId);
        assertEquals(1, rows.size());
        assertArrayEquals(corruptedBytes, rows.getFirst().itemData());
    }

    private static ItemStack customDisc(String filename) {
        ItemStack stack = new ItemStack(Material.MUSIC_DISC_CAT);
        ItemMeta meta = stack.getItemMeta();
        meta.displayName(Component.text("Test song"));
        meta.lore(List.of(Component.text("Custom lore line")));
        meta.getPersistentDataContainer().set(new NamespacedKey("customdiscs", "customdisc"),
                PersistentDataType.STRING, filename);
        stack.setItemMeta(meta);
        return stack;
    }

    private static Logger quietLogger() {
        Logger logger = Logger.getLogger("musiccenter-item-test-" + UUID.randomUUID());
        logger.setUseParentHandlers(false);
        logger.setLevel(Level.OFF);
        return logger;
    }
}
