package me.Navoei.customdiscsplugin.musiccenter.bukkit;


import org.bukkit.Material;
import org.bukkit.entity.Player;
import org.bukkit.inventory.ItemStack;
import org.bukkit.inventory.PlayerInventory;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockbukkit.mockbukkit.MockBukkit;

import java.util.HashMap;
import java.util.UUID;
import java.util.logging.Level;
import java.util.logging.Logger;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class MusicCenterMenuManagerTest {

    private final Logger logger = quietLogger();
    private MusicCenterMenuManager menuManager;
    private final java.util.concurrent.atomic.AtomicReference<Player> currentPlayer =
            new java.util.concurrent.atomic.AtomicReference<>();
    private Player player;
    private PlayerInventory inventory;
    private UUID playerId;
    private byte[] discData;

    @BeforeEach
    void setUp() {
        MockBukkit.mock();
        MusicCenterManager manager = mock(MusicCenterManager.class);
        menuManager = new MusicCenterMenuManager(manager, logger, id -> currentPlayer.get());
        player = mock(Player.class);
        inventory = mock(PlayerInventory.class);
        playerId = UUID.randomUUID();
        when(player.getUniqueId()).thenReturn(playerId);
        when(player.isOnline()).thenReturn(true);
        when(player.getInventory()).thenReturn(inventory);
        discData = MusicCenterItemCodec.serialize(new ItemStack(Material.MUSIC_DISC_CAT));
    }

    @AfterEach
    void tearDown() {
        MockBukkit.unmock();
    }

    @Test
    void deliverPendingItemConfirmed_identityChanged_doesNotMutateOldPlayerOrSave() {
        Player current = mock(Player.class);
        currentPlayer.set(current);
        when(inventory.addItem(any(ItemStack[].class))).thenReturn(new HashMap<>());

        assertFalse(menuManager.deliverPendingItemConfirmed(player, discData));
        verify(inventory, never()).addItem(any(ItemStack[].class));
        verify(player, never()).saveData();
    }

    @Test
    void deliverPendingItemConfirmed_sameOnlinePlayer_savesBeforeConfirmation() {
        currentPlayer.set(player);
        when(inventory.addItem(any(ItemStack[].class))).thenReturn(new HashMap<>());

        assertTrue(menuManager.deliverPendingItemConfirmed(player, discData));
        verify(inventory).addItem(any(ItemStack[].class));
        verify(player).saveData();
    }

    private static Logger quietLogger() {
        Logger logger = Logger.getLogger("musiccenter-menu-manager-test-" + UUID.randomUUID());
        logger.setUseParentHandlers(false);
        logger.setLevel(Level.OFF);
        return logger;
    }
}
