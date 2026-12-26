package me.Navoei.customdiscsplugin.musiccenter.bukkit;

import io.papermc.paper.datacomponent.DataComponentTypes;
import io.papermc.paper.datacomponent.item.JukeboxPlayable;

import net.kyori.adventure.key.Key;
import net.kyori.adventure.text.Component;
import net.kyori.adventure.translation.GlobalTranslator;
import net.kyori.adventure.translation.TranslationRegistry;

import org.bukkit.JukeboxSong;
import org.bukkit.Material;
import org.bukkit.NamespacedKey;
import org.bukkit.inventory.ItemStack;
import org.bukkit.inventory.meta.ItemMeta;
import org.bukkit.persistence.PersistentDataType;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockbukkit.mockbukkit.MockBukkit;

import java.text.MessageFormat;
import java.util.List;
import java.util.Locale;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

class MusicCenterTrackResolverTest {

    @BeforeEach
    void setUp() {
        MockBukkit.mock();
    }

    @AfterEach
    void tearDown() {
        MockBukkit.unmock();
    }

    @Test
    void resolveTitle_vanillaTranslatableDescription_usesResolvedText() {
        String key = "jukebox_song.minecraft.cat";
        TranslationRegistry registry = TranslationRegistry.create(Key.key("customdiscs", "test-translations-resolved"));
        registry.defaultLocale(Locale.US);
        registry.register(key, Locale.US, new MessageFormat("C418 - cat"));
        GlobalTranslator.translator().addSource(registry);
        try {
            JukeboxSong song = song();
            when(song.getDescription()).thenReturn(Component.translatable(key));
            ItemStack stack = vanillaDisc(song);

            String title = MusicCenterTrackResolver.resolveTitle(null, stack, stack.getItemMeta(), "Unknown");

            assertEquals("C418 - cat", title);
            assertNotEquals(key, title);
        } finally {
            GlobalTranslator.translator().removeSource(registry);
        }
    }

    @Test
    void resolveTitle_vanillaUnresolvedTranslatable_doesNotLeakTranslationKey() {
        String key = "jukebox_song.minecraft.cat_test_unresolved";
        JukeboxSong song = song();
        when(song.getDescription()).thenReturn(Component.translatable(key));
        ItemStack stack = vanillaDisc(song);

        String title = MusicCenterTrackResolver.resolveTitle(null, stack, stack.getItemMeta(), "Unknown");

        assertEquals("cat", title);
        assertNotEquals(key, title);
    }

    @Test
    void resolveTitle_vanillaCustomName_keepsCustomTitleOverDescription() {
        JukeboxSong song = song();
        when(song.getDescription()).thenReturn(Component.text("C418 - cat"));
        ItemStack stack = vanillaDisc(song);
        ItemMeta meta = stack.getItemMeta();
        assertNotNull(meta);
        meta.displayName(Component.text("Renamed disc"));
        stack.setItemMeta(meta);

        assertEquals("Renamed disc",
                MusicCenterTrackResolver.resolveTitle(null, stack, stack.getItemMeta(), "Unknown"));
    }

    @Test
    void resolveTitle_customDisc_keepsCustomTitleAndFilenameFallback() {
        ItemStack stack = customDisc("track.mp3");
        assertEquals("track.mp3",
                MusicCenterTrackResolver.resolveTitle(null, stack, stack.getItemMeta(), "Unknown"));

        ItemMeta meta = stack.getItemMeta();
        assertNotNull(meta);
        meta.lore(List.of(Component.text("Custom lore title")));
        stack.setItemMeta(meta);
        assertEquals("Custom lore title",
                MusicCenterTrackResolver.resolveTitle(null, stack, stack.getItemMeta(), "Unknown"));
    }

    private static JukeboxSong song() {
        JukeboxSong song = mock(JukeboxSong.class);
        when(song.getKey()).thenReturn(NamespacedKey.minecraft("cat"));
        return song;
    }

    private static ItemStack vanillaDisc(JukeboxSong song) {
        JukeboxPlayable playable = mock(JukeboxPlayable.class);
        when(playable.jukeboxSong()).thenReturn(song);
        ItemStack stack = new ItemStack(Material.MUSIC_DISC_CAT);
        stack.setData(DataComponentTypes.JUKEBOX_PLAYABLE, playable);
        return stack;
    }

    private static ItemStack customDisc(String filename) {
        ItemStack stack = new ItemStack(Material.MUSIC_DISC_CAT);
        ItemMeta meta = stack.getItemMeta();
        assertNotNull(meta);
        meta.getPersistentDataContainer().set(new NamespacedKey("customdiscs", "customdisc"),
                PersistentDataType.STRING, filename);
        stack.setItemMeta(meta);
        return stack;
    }
}
