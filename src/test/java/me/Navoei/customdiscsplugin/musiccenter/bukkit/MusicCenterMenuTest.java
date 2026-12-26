package me.Navoei.customdiscsplugin.musiccenter.bukkit;

import me.Navoei.customdiscsplugin.language.Lang;
import me.Navoei.customdiscsplugin.musiccenter.CenterLoadState;
import me.Navoei.customdiscsplugin.musiccenter.CenterPlaybackStatus;
import me.Navoei.customdiscsplugin.musiccenter.CenterPosition;
import me.Navoei.customdiscsplugin.musiccenter.CenterRecord;
import me.Navoei.customdiscsplugin.musiccenter.CenterSession;
import me.Navoei.customdiscsplugin.musiccenter.CenterStatus;
import me.Navoei.customdiscsplugin.musiccenter.DiscRecord;
import me.Navoei.customdiscsplugin.musiccenter.RepeatMode;

import net.kyori.adventure.text.Component;
import net.kyori.adventure.text.serializer.plain.PlainTextComponentSerializer;

import org.bukkit.Location;
import org.bukkit.Material;
import org.bukkit.configuration.file.YamlConfiguration;
import org.bukkit.entity.Player;
import org.bukkit.inventory.Inventory;
import org.bukkit.inventory.ItemStack;
import org.bukkit.inventory.meta.ItemMeta;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockbukkit.mockbukkit.MockBukkit;

import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.logging.Level;
import java.util.logging.Logger;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

class MusicCenterMenuTest {

    private static final Pattern PLACEHOLDER = Pattern.compile("%[A-Z_]+%");
    private static final Logger QUIET_LOGGER = quietLogger();

    private final UUID centerId = UUID.randomUUID();
    private final UUID playerId = UUID.randomUUID();
    private final CenterPosition position = new CenterPosition(UUID.randomUUID(), 10, 64, -5);

    private Player player;
    private MusicCenterPlaybackManager playback;

    @BeforeEach
    void setUp() {
        MockBukkit.mock();
        Lang.setLangs(loadLangs("en", "ru"), "en");
        player = mock(Player.class);
        when(player.getUniqueId()).thenReturn(playerId);
        when(player.locale()).thenReturn(Locale.ENGLISH);
        playback = mock(MusicCenterPlaybackManager.class);
    }

    @AfterEach
    void tearDown() {
        MockBukkit.unmock();
    }

    @Test
    void isControlSlot_onlyBottomRowButtonsAreActive() {
        for (int slot = 0; slot < MusicCenterMenu.MENU_SIZE; slot++) {
            boolean expected = slot == 37 || slot == 39 || slot == 40 || slot == 41 || slot == 43;
            assertEquals(expected, MusicCenterMenu.isControlSlot(slot), "slot " + slot);
        }
    }

    @Test
    void render_emptyLibrary_hasCompact45SlotLayoutAndAddHint() {
        CenterSession session = session(List.of());
        CenterPlaybackStatus status = status(false, null, null, false, RepeatMode.OFF, List.of());

        MusicCenterMenu menu = render(session, status);

        Inventory inventory = menu.getInventory();
        assertEquals(45, inventory.getSize());
        for (int slot = 0; slot < MusicCenterMenu.LIBRARY_END; slot++) {
            assertEmpty(inventory.getItem(slot), "library slot " + slot);
        }
        assertEmpty(inventory.getItem(36), "gap 36");
        assertEmpty(inventory.getItem(38), "gap 38");
        assertEmpty(inventory.getItem(42), "gap 42");
        assertEmpty(inventory.getItem(44), "gap 44");

        ItemStack shuffle = inventory.getItem(37);
        assertNotNull(shuffle);
        assertEquals(Material.SPECTRAL_ARROW, shuffle.getType());
        assertEquals("Shuffle: Disabled", plainName(shuffle));
        assertFalse(glint(shuffle));
        assertEquals(List.of("Toggle shuffle playback."), plainLore(shuffle));

        ItemStack previous = inventory.getItem(39);
        assertNotNull(previous);
        assertEquals(Material.ARROW, previous.getType());
        assertEquals("Previous", plainName(previous));
        assertEquals(List.of("Go back in playback history."), plainLore(previous));

        ItemStack playStop = inventory.getItem(40);
        assertNotNull(playStop);
        assertEquals(Material.LIME_DYE, playStop.getType());
        assertEquals("Start", plainName(playStop));
        assertEquals(List.of("Start playback from the selected disc.", addHint()), plainLore(playStop));

        ItemStack next = inventory.getItem(41);
        assertNotNull(next);
        assertEquals(Material.ARROW, next.getType());
        assertEquals("Next", plainName(next));
        assertEquals(List.of("Play the next disc in the queue."), plainLore(next));

        ItemStack repeat = inventory.getItem(43);
        assertNotNull(repeat);
        assertEquals(Material.COMPARATOR, repeat.getType());
        assertEquals("Repeat", plainName(repeat));
        assertEquals(List.of("> Off", "Queue", "One track", "Change the repeat mode."), plainLore(repeat));
        assertFalse(glint(repeat));
    }

    @Test
    void render_playingTrack_usesStopButtonWithTrackNumberAndMarksCurrentDisc() {
        DiscRecord first = disc(0, "First", "Original first lore");
        DiscRecord second = disc(1, "Second", "Original second lore");
        DiscRecord third = disc(2, "Third", "Original third lore");
        List<DiscRecord> discs = List.of(first, second, third);
        byte[] secondBytes = second.itemData();
        CenterSession session = session(discs);
        CenterPlaybackStatus status = status(true, second.id(), "Second", false, RepeatMode.OFF,
                List.of(first.id(), second.id(), third.id()));

        MusicCenterMenu menu = render(session, status);

        Inventory inventory = menu.getInventory();
        ItemStack playStop = inventory.getItem(40);
        assertNotNull(playStop);
        assertEquals(Material.RED_DYE, playStop.getType());
        assertEquals("Stop", plainName(playStop));
        assertEquals(List.of("Track: Second", "Number: 2/3",
                "Stop playback without switching the disc.", addHint()), plainLore(playStop));

        ItemStack firstCopy = inventory.getItem(0);
        ItemStack secondCopy = inventory.getItem(1);
        assertNotNull(firstCopy);
        assertNotNull(secondCopy);
        assertFalse(glint(firstCopy));
        assertTrue(glint(secondCopy));
        assertEquals("First", plainName(firstCopy));
        assertEquals("Second", plainName(secondCopy));
        assertEquals(List.of("Original first lore", "Left-click: take, place, or swap.",
                "Right-click: play the disc or place it.",
                "Shift+left-click: move the disc.", "Press Q: drop the disc."), plainLore(firstCopy));
        assertEquals(List.of("Original second lore", "Now playing",
                "Left-click: take, place, or swap.",
                "Right-click: play the disc or place it.",
                "Shift+left-click: move the disc.", "Press Q: drop the disc."), plainLore(secondCopy));
        assertArrayEquals(secondBytes, second.itemData());
    }

    @Test
    void render_stoppedSelectedTrack_showsGreenStartWithTrackNumber() {
        DiscRecord first = disc(0, "First", "Original lore");
        DiscRecord second = disc(1, "Second", "Original lore");
        CenterSession session = session(List.of(first, second));
        CenterPlaybackStatus status = status(false, second.id(), null, false, RepeatMode.OFF,
                List.of(first.id(), second.id()));

        MusicCenterMenu menu = render(session, status);

        ItemStack playStop = menu.getInventory().getItem(40);
        assertNotNull(playStop);
        assertEquals(Material.LIME_DYE, playStop.getType());
        assertEquals("Start", plainName(playStop));
        assertEquals(List.of("Track: Original lore", "Number: 2/2",
                "Start playback from the selected disc.", addHint()), plainLore(playStop));
        assertFalse(glint(menu.getInventory().getItem(1)));
    }

    @Test
    void render_activeModes_glintAndRepeatMarksActiveMode() {
        DiscRecord first = disc(0, "First", "Original lore");
        CenterSession session = session(List.of(first));

        CenterPlaybackStatus shuffleAndQueue = status(false, first.id(), null, true, RepeatMode.QUEUE,
                List.of(first.id()));
        MusicCenterMenu menu = render(session, shuffleAndQueue);

        ItemStack shuffle = menu.getInventory().getItem(37);
        assertNotNull(shuffle);
        assertEquals("Shuffle: Enabled", plainName(shuffle));
        assertTrue(glint(shuffle));
        ItemStack repeat = menu.getInventory().getItem(43);
        assertNotNull(repeat);
        assertTrue(glint(repeat));
        assertEquals(List.of("Off", "> Queue", "One track", "Change the repeat mode."), plainLore(repeat));

        MusicCenterMenu oneMenu = render(session, status(false, first.id(), null, false, RepeatMode.ONE,
                List.of(first.id())));
        ItemStack oneRepeat = oneMenu.getInventory().getItem(43);
        assertNotNull(oneRepeat);
        assertTrue(glint(oneRepeat));
        assertEquals(List.of("Off", "Queue", "> One track", "Change the repeat mode."), plainLore(oneRepeat));
    }

    @Test
    void render_heldDisc_hidesOwnSlotAndMarksReservedForOtherViewers() {
        DiscRecord first = disc(0, "First", "Original lore");
        byte[] originalBytes = first.itemData();
        CenterSession session = session(List.of(first));
        MusicCenterMenu ownerMenu = prepareMenu();
        ownerMenu.setHeldDisc(new MusicCenterMenu.HeldDisc(0, first.id(), first.itemData()));
        render(ownerMenu, session, status(false, null, null, false, RepeatMode.OFF, List.of(first.id())));
        assertEmpty(ownerMenu.getInventory().getItem(0), "held slot must be hidden from owner");

        MusicCenterMenu otherMenu = prepareMenu();
        when(playback.status(centerId)).thenReturn(Optional.of(
                status(false, null, null, false, RepeatMode.OFF, List.of(first.id()))));
        MusicCenterMenuManager.render(otherMenu, player, session, playback, QUIET_LOGGER, java.util.Set.of(0));
        ItemStack copy = otherMenu.getInventory().getItem(0);
        assertNotNull(copy);
        assertEquals(List.of("Original lore", "Reserved by another player.",
                "Left-click: take, place, or swap.",
                "Right-click: play the disc or place it.",
                "Shift+left-click: move the disc.", "Press Q: drop the disc."), plainLore(copy));
        assertArrayEquals(originalBytes, first.itemData());
    }

    @Test
    void render_pendingInsert_showsIncomingDiscAtReservedSlotForOwner() {
        DiscRecord held = disc(0, "Held", "Held lore");
        DiscRecord replacement = disc(0, "Replacement", "Replacement lore");
        CenterSession session = session(List.of(held));
        MusicCenterMenu menu = prepareMenu();
        menu.setHeldDisc(new MusicCenterMenu.HeldDisc(0, held.id(), held.itemData()));
        menu.setPendingInsert(new MusicCenterMenu.PendingInsert(UUID.randomUUID(), 0, replacement.itemData()));
        render(menu, session, status(false, null, null, false, RepeatMode.OFF, List.of(held.id())));
        ItemStack copy = menu.getInventory().getItem(0);
        assertNotNull(copy);
        assertEquals(Material.MUSIC_DISC_CAT, copy.getType());
        assertEquals("Replacement", plainName(copy));
        assertTrue(plainLore(copy).contains("Left-click: take, place, or swap."));
    }

    @Test
    void render_russianLocale_usesRussianLabels() {
        when(player.locale()).thenReturn(Locale.forLanguageTag("ru"));
        CenterSession session = session(List.of());
        MusicCenterMenu menu = render(session, status(false, null, null, false, RepeatMode.OFF, List.of()));

        assertEquals("Пуск", plainName(menu.getInventory().getItem(40)));
        assertEquals(List.of("Запустить воспроизведение с выбранной пластинки.",
                "Держи пластинку на курсоре, положи её в фонотеку или нажми Shift+ЛКМ по ней в инвентаре."),
                plainLore(menu.getInventory().getItem(40)));
        assertEquals("Перемешивание: Выключено", plainName(menu.getInventory().getItem(37)));
        assertEquals(List.of("> Выкл.", "Вся очередь", "Один трек", "Изменить режим повтора."),
                plainLore(menu.getInventory().getItem(43)));
    }

    @Test
    void langFiles_enAndRu_haveSameKeysAndPlaceholders() {
        YamlConfiguration english = loadLang("en");
        YamlConfiguration russian = loadLang("ru");
        assertEquals(english.getKeys(false), russian.getKeys(false));
        for (String key : english.getKeys(false)) {
            assertEquals(placeholders(english.getString(key)), placeholders(russian.getString(key)),
                    "Placeholders differ for key " + key);
        }
    }

    private MusicCenterMenu render(CenterSession session, CenterPlaybackStatus status) {
        MusicCenterMenu menu = prepareMenu();
        render(menu, session, status);
        return menu;
    }

    private MusicCenterMenu prepareMenu() {
        return new MusicCenterMenu(playerId, centerId, position,
                new Location(null, position.x(), position.y(), position.z()), Component.text("Music center"));
    }

    private void render(MusicCenterMenu menu, CenterSession session, CenterPlaybackStatus status) {
        when(playback.status(centerId)).thenReturn(Optional.of(status));
        MusicCenterMenuManager.render(menu, player, session, playback, QUIET_LOGGER);
    }

    private CenterSession session(List<DiscRecord> discs) {
        CenterRecord center = new CenterRecord(centerId, position, 7L, false, RepeatMode.OFF, null,
                CenterStatus.ACTIVE, 1L, 1L);
        return new CenterSession(position, center, discs, CenterLoadState.READY, null);
    }

    private CenterPlaybackStatus status(boolean playing, UUID currentId, String title, boolean shuffle,
                                        RepeatMode repeatMode, List<UUID> order) {
        return new CenterPlaybackStatus(centerId, playing, currentId, title, false, shuffle, repeatMode, 3L, order);
    }

    private DiscRecord disc(int slot, String name, String lore) {
        ItemStack stack = new ItemStack(Material.MUSIC_DISC_CAT);
        ItemMeta meta = stack.getItemMeta();
        assertNotNull(meta);
        meta.displayName(Component.text(name));
        meta.lore(List.of(Component.text(lore)));
        stack.setItemMeta(meta);
        byte[] bytes = MusicCenterItemCodec.serialize(stack);
        return new DiscRecord(UUID.randomUUID(), centerId, slot, bytes, 1L, 1L);
    }

    private static String addHint() {
        return "Keep a disc on your cursor, place it in the library, or shift-click a disc in your inventory.";
    }

    private static String plainName(ItemStack item) {
        ItemMeta meta = item.getItemMeta();
        assertNotNull(meta);
        assertNotNull(meta.displayName());
        return PlainTextComponentSerializer.plainText().serialize(meta.displayName());
    }

    private static List<String> plainLore(ItemStack item) {
        ItemMeta meta = item.getItemMeta();
        assertNotNull(meta);
        List<Component> lore = meta.lore();
        if (lore == null) {
            return List.of();
        }
        List<String> result = new ArrayList<>();
        for (Component line : lore) {
            result.add(PlainTextComponentSerializer.plainText().serialize(line));
        }
        return result;
    }

    private static boolean glint(ItemStack item) {
        ItemMeta meta = item.getItemMeta();
        assertNotNull(meta);
        return meta.hasEnchantmentGlintOverride()
                && Boolean.TRUE.equals(meta.getEnchantmentGlintOverride());
    }

    private static void assertEmpty(ItemStack item, String description) {
        assertTrue(item == null || item.getType().isAir(), description);
    }

    private static Map<String, YamlConfiguration> loadLangs(String... locales) {
        Map<String, YamlConfiguration> result = new LinkedHashMap<>();
        for (String locale : locales) {
            result.put(locale, loadLang(locale));
        }
        return result;
    }

    private static YamlConfiguration loadLang(String locale) {
        var stream = MusicCenterMenuTest.class.getResourceAsStream("/langs/" + locale + ".yml");
        assertNotNull(stream, "Missing lang resource " + locale);
        return YamlConfiguration.loadConfiguration(new InputStreamReader(stream, StandardCharsets.UTF_8));
    }

    private static List<String> placeholders(String value) {
        if (value == null) {
            return List.of();
        }
        List<String> found = new ArrayList<>();
        Matcher matcher = PLACEHOLDER.matcher(value);
        while (matcher.find()) {
            found.add(matcher.group());
        }
        return found;
    }

    private static Logger quietLogger() {
        Logger logger = Logger.getLogger("musiccenter-menu-test");
        logger.setUseParentHandlers(false);
        logger.setLevel(Level.OFF);
        return logger;
    }
}
