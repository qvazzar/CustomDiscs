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
import net.kyori.adventure.text.serializer.legacy.LegacyComponentSerializer;
import net.kyori.adventure.text.serializer.plain.PlainTextComponentSerializer;

import org.bukkit.Location;
import org.bukkit.Material;
import org.bukkit.NamespacedKey;
import org.bukkit.configuration.file.YamlConfiguration;
import org.bukkit.entity.Player;
import org.bukkit.inventory.Inventory;
import org.bukkit.inventory.ItemStack;
import org.bukkit.inventory.meta.ItemMeta;
import org.bukkit.inventory.meta.components.CustomModelDataComponent;
import org.bukkit.persistence.PersistentDataType;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockbukkit.mockbukkit.MockBukkit;
import org.mockbukkit.mockbukkit.inventory.meta.ItemMetaMock;

import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.EnumMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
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
        assertEquals("Перемешивание: Выключено", plainName(shuffle));
        assertFalse(glint(shuffle));
        assertEquals(List.of("Переключить случайный порядок."), plainLore(shuffle));

        ItemStack previous = inventory.getItem(39);
        assertNotNull(previous);
        assertEquals(Material.ARROW, previous.getType());
        assertEquals("Назад", plainName(previous));
        assertEquals(List.of("Предыдущая пластинка по кругу. В перемешивании — назад по истории."),
                plainLore(previous));

        ItemStack playStop = inventory.getItem(40);
        assertNotNull(playStop);
        assertEquals(Material.LIME_DYE, playStop.getType());
        assertEquals("Пуск", plainName(playStop));
        assertEquals(List.of("Запустить воспроизведение с выбранной пластинки.", addHint()), plainLore(playStop));

        ItemStack next = inventory.getItem(41);
        assertNotNull(next);
        assertEquals(Material.ARROW, next.getType());
        assertEquals("Далее", plainName(next));
        assertEquals(List.of("Следующая пластинка по кругу. В перемешивании — вперёд по истории, затем случайная."),
                plainLore(next));

        ItemStack repeat = inventory.getItem(43);
        assertNotNull(repeat);
        assertEquals(Material.COMPARATOR, repeat.getType());
        assertEquals("Повтор", plainName(repeat));
        assertEquals(List.of("Выкл.", "Вся очередь", "Один трек", "Изменить режим повтора."), plainLore(repeat));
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
        assertEquals("Стоп", plainName(playStop));
        assertEquals(List.of("Трек: Second", "Номер: 2/3",
                "Остановить воспроизведение без смены пластинки.", addHint()), plainLore(playStop));

        ItemStack firstCopy = inventory.getItem(0);
        ItemStack secondCopy = inventory.getItem(1);
        assertNotNull(firstCopy);
        assertNotNull(secondCopy);
        assertFalse(glint(firstCopy));
        assertTrue(glint(secondCopy));
        assertEquals("First", plainName(firstCopy));
        assertEquals("Second", plainName(secondCopy));
        assertEquals(List.of("Original first lore", "ЛКМ: взять, положить или обменять.",
                "ПКМ: запустить пластинку или положить её.",
                "Shift+ЛКМ: переместить пластинку.", "Нажми Q: выбросить пластинку."), plainLore(firstCopy));
        assertEquals(List.of("Original second lore", "Сейчас играет",
                "ЛКМ: взять, положить или обменять.",
                "ПКМ: запустить пластинку или положить её.",
                "Shift+ЛКМ: переместить пластинку.", "Нажми Q: выбросить пластинку."), plainLore(secondCopy));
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
        assertEquals("Пуск", plainName(playStop));
        assertEquals(List.of("Трек: Original lore", "Номер: 2/2",
                "Запустить воспроизведение с выбранной пластинки.", addHint()), plainLore(playStop));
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
        assertEquals("Перемешивание: Включено", plainName(shuffle));
        assertTrue(glint(shuffle));
        ItemStack repeat = menu.getInventory().getItem(43);
        assertNotNull(repeat);
        assertTrue(glint(repeat));
        assertEquals(List.of("Выкл.", "> Вся очередь", "Один трек", "Изменить режим повтора."), plainLore(repeat));

        MusicCenterMenu oneMenu = render(session, status(false, first.id(), null, false, RepeatMode.ONE,
                List.of(first.id())));
        ItemStack oneRepeat = oneMenu.getInventory().getItem(43);
        assertNotNull(oneRepeat);
        assertTrue(glint(oneRepeat));
        assertEquals(List.of("Выкл.", "Вся очередь", "> Один трек", "Изменить режим повтора."),
                plainLore(oneRepeat));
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
        MusicCenterMenuManager.render(otherMenu, player, session, playback, QUIET_LOGGER, Set.of(0),
                MusicCenterGuiConfig.defaults());
        ItemStack copy = otherMenu.getInventory().getItem(0);
        assertNotNull(copy);
        assertEquals(List.of("Original lore", "Зарезервировано другим игроком.",
                "ЛКМ: взять, положить или обменять.",
                "ПКМ: запустить пластинку или положить её.",
                "Shift+ЛКМ: переместить пластинку.", "Нажми Q: выбросить пластинку."), plainLore(copy));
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
        assertTrue(plainLore(copy).contains("ЛКМ: взять, положить или обменять."));
    }

    @Test
    void render_ignoresPlayerLocaleAndUsesSharedRussianDefaults() {
        CenterSession session = session(List.of());
        when(player.locale()).thenReturn(Locale.forLanguageTag("ru"));
        MusicCenterMenu russianMenu = render(session, status(false, null, null, false, RepeatMode.OFF, List.of()));
        when(player.locale()).thenReturn(Locale.ENGLISH);
        MusicCenterMenu englishMenu = render(session, status(false, null, null, false, RepeatMode.OFF, List.of()));

        for (MusicCenterMenu menu : List.of(russianMenu, englishMenu)) {
            assertEquals("Пуск", plainName(menu.getInventory().getItem(40)));
            assertEquals(List.of("Запустить воспроизведение с выбранной пластинки.", addHint()),
                    plainLore(menu.getInventory().getItem(40)));
            assertEquals("Перемешивание: Выключено", plainName(menu.getInventory().getItem(37)));
            assertEquals(List.of("Выкл.", "Вся очередь", "Один трек", "Изменить режим повтора."),
                    plainLore(menu.getInventory().getItem(43)));
        }
    }

    @Test
    void render_customConfig_appliesMaterialModelDataLoreAndPlaceholdersAcrossAllStates() {
        MusicCenterGuiConfig config = customConfig();
        DiscRecord first = disc(0, "First", "Original first lore");
        DiscRecord second = disc(1, "Second", "Original second lore");
        CenterSession session = session(List.of(first, second));

        MusicCenterMenu stoppedMenu = render(session,
                status(false, null, null, false, RepeatMode.OFF, List.of(first.id(), second.id())), config);
        assertControlMatches(stoppedMenu, MusicCenterMenu.CONTROL_PREVIOUS,
                config, MusicCenterGuiConfig.ControlState.PREVIOUS,
                "Выключено", "Выкл.", null, 0, 0);
        assertControlMatches(stoppedMenu, MusicCenterMenu.CONTROL_NEXT,
                config, MusicCenterGuiConfig.ControlState.NEXT,
                "Выключено", "Выкл.", null, 0, 0);
        assertControlMatches(stoppedMenu, MusicCenterMenu.CONTROL_PLAY,
                config, MusicCenterGuiConfig.ControlState.PLAY,
                "Выключено", "Выкл.", null, 0, 0);
        assertControlMatches(stoppedMenu, MusicCenterMenu.CONTROL_SHUFFLE,
                config, MusicCenterGuiConfig.ControlState.SHUFFLE_OFF,
                "Выключено", "Выкл.", null, 0, 0);
        assertControlMatches(stoppedMenu, MusicCenterMenu.CONTROL_REPEAT,
                config, MusicCenterGuiConfig.ControlState.REPEAT_OFF,
                "Выключено", "Выкл.", null, 0, 0);

        MusicCenterMenu playingMenu = render(session,
                status(true, second.id(), "Second", true, RepeatMode.QUEUE,
                        List.of(first.id(), second.id())), config);
        assertControlMatches(playingMenu, MusicCenterMenu.CONTROL_PLAY,
                config, MusicCenterGuiConfig.ControlState.STOP,
                "Включено", "Вся очередь", "Second", 2, 2);
        assertControlMatches(playingMenu, MusicCenterMenu.CONTROL_SHUFFLE,
                config, MusicCenterGuiConfig.ControlState.SHUFFLE_ON,
                "Включено", "Вся очередь", "Second", 2, 2);
        assertControlMatches(playingMenu, MusicCenterMenu.CONTROL_REPEAT,
                config, MusicCenterGuiConfig.ControlState.REPEAT_ALL,
                "Включено", "Вся очередь", "Second", 2, 2);

        MusicCenterMenu repeatOneMenu = render(session,
                status(false, first.id(), null, false, RepeatMode.ONE, List.of(first.id(), second.id())), config);
        assertControlMatches(repeatOneMenu, MusicCenterMenu.CONTROL_PLAY,
                config, MusicCenterGuiConfig.ControlState.PLAY,
                "Выключено", "Один трек", "Original first lore", 1, 2);
        assertControlMatches(repeatOneMenu, MusicCenterMenu.CONTROL_REPEAT,
                config, MusicCenterGuiConfig.ControlState.REPEAT_ONE,
                "Выключено", "Один трек", "Original first lore", 1, 2);

        MusicCenterMenu unknownTrackMenu = render(session,
                status(true, UUID.randomUUID(), null, false, RepeatMode.OFF, List.of(first.id())), config);
        assertControlMatches(unknownTrackMenu, MusicCenterMenu.CONTROL_PLAY,
                config, MusicCenterGuiConfig.ControlState.STOP,
                "Выключено", "Выкл.", "Unknown custom", 0, 1);
    }

    @Test
    void render_customDiscOverridesApplyOnlyToCopiesAndKeepStoredMetadata() {
        MusicCenterGuiConfig config = customConfig();
        DiscRecord first = disc(0, "First", "Original first lore");
        DiscRecord second = disc(1, "Second", "Original second lore");
        byte[] firstBytes = first.itemData();
        byte[] secondBytes = second.itemData();
        CenterSession session = session(List.of(first, second));
        MusicCenterMenu menu = render(session,
                status(true, first.id(), "First", false, RepeatMode.OFF,
                        List.of(first.id(), second.id())), config);

        ItemStack playingCopy = menu.getInventory().getItem(0);
        assertNotNull(playingCopy);
        assertEquals(Material.PAPER, playingCopy.getType());
        assertEquals("Disc Override", plainName(playingCopy));
        ItemMeta playingMeta = playingCopy.getItemMeta();
        assertNotNull(playingMeta);
        assertTrue(playingMeta.hasCustomModelData());
        assertEquals(777, playingMeta.getCustomModelData());
        assertTrue(glint(playingCopy));
        assertEquals(List.of("Override singleton", "Playing mark", "Custom hint"), plainLore(playingCopy));

        ItemStack idleCopy = menu.getInventory().getItem(1);
        assertNotNull(idleCopy);
        assertEquals(Material.PAPER, idleCopy.getType());
        assertFalse(glint(idleCopy));
        assertEquals(List.of("Override singleton", "Custom hint"), plainLore(idleCopy));

        assertArrayEquals(firstBytes, first.itemData());
        assertArrayEquals(secondBytes, second.itemData());
        ItemStack stored = MusicCenterItemCodec.deserialize(first.itemData());
        assertEquals(Material.MUSIC_DISC_CAT, stored.getType());
        ItemMeta storedMeta = stored.getItemMeta();
        assertNotNull(storedMeta);
        assertEquals("First", PlainTextComponentSerializer.plainText().serialize(storedMeta.displayName()));
        assertEquals(List.of("Original first lore"), plainLore(stored));
        assertFalse(storedMeta.hasItemModel());
        assertFalse(storedMeta.hasCustomModelData());
        assertFalse(storedMeta.hasCustomModelDataComponent());
    }

    @Test
    void render_stringCustomModelData_appliesToEveryStateAndDiscCopyWithoutChangingOriginals() {
        MusicCenterGuiConfig numeric = customConfig();
        EnumMap<MusicCenterGuiConfig.ControlState, MusicCenterGuiConfig.ItemTemplate> items =
                new EnumMap<>(MusicCenterGuiConfig.ControlState.class);
        for (MusicCenterGuiConfig.ControlState state : MusicCenterGuiConfig.ControlState.values()) {
            MusicCenterGuiConfig.ItemTemplate template = numeric.item(state);
            String configured = state == MusicCenterGuiConfig.ControlState.REPEAT_ONE
                    ? "1008"
                    : "model_" + state.key();
            items.put(state, new MusicCenterGuiConfig.ItemTemplate(
                    template.material(), template.name(), template.itemModel(),
                    MusicCenterGuiConfig.CustomModelDataValue.text(configured),
                    template.lore(), template.glint()));
        }
        MusicCenterGuiConfig.DiscTemplate numericDisc = numeric.disc();
        MusicCenterGuiConfig.DiscTemplate discTemplate = new MusicCenterGuiConfig.DiscTemplate(
                numericDisc.material(), numericDisc.name(), numericDisc.itemModel(),
                MusicCenterGuiConfig.CustomModelDataValue.text("model:disc_copy"),
                numericDisc.lore(), numericDisc.currentMark(), numericDisc.reservedMark(),
                numericDisc.hints(), numericDisc.currentGlint(), numericDisc.unknownTitle());
        MusicCenterGuiConfig config = new MusicCenterGuiConfig(numeric.title(), numeric.labels(), items,
                discTemplate);

        for (MusicCenterGuiConfig.ControlState state : MusicCenterGuiConfig.ControlState.values()) {
            ItemMetaMock meta = new ItemMetaMock();
            MusicCenterMenuManager.applyControlMeta(meta, config.item(state), Map.of(), Set.of());
            assertEquals(config.item(state).itemModel(), meta.getItemModel(), "Item model for " + state.key());
            CustomModelDataComponent component = meta.getCustomModelDataComponent();
            String expected = state == MusicCenterGuiConfig.ControlState.REPEAT_ONE
                    ? "1008"
                    : "model_" + state.key();
            assertEquals(List.of(expected), component.getStrings(), "Strings for " + state.key());
            assertTrue(component.getFloats().isEmpty(), "Unexpected floats for " + state.key());
        }

        ItemMetaMock discMeta = new ItemMetaMock();
        CustomModelDataComponent originalComponent = discMeta.getCustomModelDataComponent();
        originalComponent.setFloats(List.of(5.0f, 6.0f));
        originalComponent.setFlags(List.of(true));
        originalComponent.setStrings(List.of("old-first", "old-second"));
        discMeta.setCustomModelDataComponent(originalComponent);
        assertTrue(MusicCenterMenuManager.applyDiscMeta(discMeta, discTemplate));
        assertEquals(NamespacedKey.fromString("custom:disc_model"), discMeta.getItemModel());
        CustomModelDataComponent copyComponent = discMeta.getCustomModelDataComponent();
        assertEquals(List.of("model:disc_copy", "old-second"), copyComponent.getStrings());
        assertEquals(List.of(5.0f, 6.0f), copyComponent.getFloats());
        assertEquals(List.of(true), copyComponent.getFlags());

        DiscRecord disc = disc(0, "Component disc", "Original component lore");
        byte[] storedBytes = disc.itemData();
        CenterSession session = session(List.of(disc));
        render(session,
                status(false, null, null, false, RepeatMode.OFF, List.of(disc.id())), config);
        assertArrayEquals(storedBytes, disc.itemData());
        ItemStack reloaded = MusicCenterItemCodec.deserialize(disc.itemData());
        ItemMeta reloadedMeta = reloaded.getItemMeta();
        assertNotNull(reloadedMeta);
        assertEquals("Component disc", PlainTextComponentSerializer.plainText()
                .serialize(reloadedMeta.displayName()));
        assertEquals(List.of("Original component lore"), plainLore(reloaded));
        assertFalse(reloadedMeta.hasItemModel());
        assertFalse(reloadedMeta.hasCustomModelData());
    }

    @Test
    void applyDiscMeta_numericCustomModelDataReplacesFirstFloatAndKeepsOtherComponentFields() {
        MusicCenterGuiConfig numeric = customConfig();
        ItemMetaMock meta = new ItemMetaMock();
        CustomModelDataComponent component = meta.getCustomModelDataComponent();
        component.setFloats(List.of(5.0f, 6.0f));
        component.setFlags(List.of(true));
        component.setStrings(List.of("keep-first", "keep-second"));
        meta.setCustomModelDataComponent(component);

        assertTrue(MusicCenterMenuManager.applyDiscMeta(meta, numeric.disc()));
        assertEquals(NamespacedKey.fromString("custom:disc_model"), meta.getItemModel());
        CustomModelDataComponent result = meta.getCustomModelDataComponent();
        assertEquals(List.of(777.0f, 6.0f), result.getFloats());
        assertEquals(List.of("keep-first", "keep-second"), result.getStrings());
        assertEquals(List.of(true), result.getFlags());
    }

    @Test
    void render_corruptDisc_usesConfiguredUnknownTitle() {
        DiscRecord corrupt = new DiscRecord(UUID.randomUUID(), centerId, 0, new byte[]{1, 2, 3}, 1L, 1L);
        CenterSession session = session(List.of(corrupt));
        MusicCenterMenu menu = render(session,
                status(false, null, null, false, RepeatMode.OFF, List.of(corrupt.id())), customConfig());
        ItemStack fallback = menu.getInventory().getItem(0);
        assertNotNull(fallback);
        assertEquals(Material.BARRIER, fallback.getType());
        assertEquals("Unknown custom", plainName(fallback));
    }

    @Test
    void applyModel_numericCustomModelData_setsFirstFloatAndKeepsOtherComponentFields() {
        ItemMetaMock meta = componentMeta(List.of(5.0f, 6.0f), List.of(true), List.of("keep"));
        NamespacedKey key = NamespacedKey.fromString("custom:model");

        MusicCenterMenuManager.applyModel(meta, key, MusicCenterGuiConfig.CustomModelDataValue.number(42));

        assertEquals(key, meta.getItemModel());
        CustomModelDataComponent component = meta.getCustomModelDataComponent();
        assertEquals(List.of(42.0f, 6.0f), component.getFloats());
        assertEquals(List.of(true), component.getFlags());
        assertEquals(List.of("keep"), component.getStrings());
    }

    @Test
    void applyModel_stringCustomModelData_setsFirstStringAndKeepsOtherComponentFields() {
        ItemMetaMock meta = componentMeta(List.of(5.0f), List.of(false), List.of("first", "second"));
        NamespacedKey key = NamespacedKey.fromString("custom:model");

        MusicCenterMenuManager.applyModel(meta, key, MusicCenterGuiConfig.CustomModelDataValue.text("1008"));

        assertEquals(key, meta.getItemModel());
        CustomModelDataComponent component = meta.getCustomModelDataComponent();
        assertEquals(List.of("1008", "second"), component.getStrings());
        assertEquals(List.of(5.0f), component.getFloats());
        assertEquals(List.of(false), component.getFlags());
    }

    @Test
    void applyModel_numericCustomModelDataWithoutComponent_usesFloatCustomModelData() {
        ItemMetaMock meta = new ItemMetaMock();
        NamespacedKey key = NamespacedKey.fromString("custom:model");

        MusicCenterMenuManager.applyModel(meta, key, MusicCenterGuiConfig.CustomModelDataValue.number(42));

        assertEquals(key, meta.getItemModel());
        assertTrue(meta.hasCustomModelData());
        assertEquals(42, meta.getCustomModelData());
        assertFalse(meta.hasCustomModelDataComponent());
    }

    @Test
    void render_titlePlaceholder_sameAtPlayingAndStoppedForCustomFilename() {
        DiscRecord disc = customDisc(0, "track.mp3");
        CenterSession session = session(List.of(disc));

        MusicCenterMenu stopped = render(session,
                status(false, disc.id(), null, false, RepeatMode.OFF, List.of(disc.id())));
        assertEquals(List.of("Трек: track.mp3", "Номер: 1/1",
                "Запустить воспроизведение с выбранной пластинки.", addHint()),
                plainLore(stopped.getInventory().getItem(40)));

        MusicCenterMenu playing = render(session,
                status(true, disc.id(), "track.mp3", false, RepeatMode.OFF, List.of(disc.id())));
        assertEquals(List.of("Трек: track.mp3", "Номер: 1/1",
                "Остановить воспроизведение без смены пластинки.", addHint()),
                plainLore(playing.getInventory().getItem(40)));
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

    @Test
    void langFiles_noLongerContainMusicCenterGuiStrings() {
        YamlConfiguration english = loadLang("en");
        YamlConfiguration russian = loadLang("ru");
        for (String key : List.of("music-center-title", "music-center-control-previous-name",
                "music-center-hint-left-click", "music-center-unknown-track")) {
            assertFalse(english.contains(key), key + " must not be in en.yml");
            assertFalse(russian.contains(key), key + " must not be in ru.yml");
        }
        assertTrue(english.contains("music-center-access-denied"));
        assertTrue(english.contains("music-center-file-unavailable"));
    }

    private MusicCenterMenu render(CenterSession session, CenterPlaybackStatus status) {
        return render(session, status, MusicCenterGuiConfig.defaults());
    }

    private MusicCenterMenu render(CenterSession session, CenterPlaybackStatus status,
                                   MusicCenterGuiConfig config) {
        MusicCenterMenu menu = prepareMenu();
        render(menu, session, status, config);
        return menu;
    }

    private MusicCenterMenu prepareMenu() {
        return new MusicCenterMenu(playerId, centerId, position,
                new Location(null, position.x(), position.y(), position.z()), Component.text("Music center"));
    }

    private void render(MusicCenterMenu menu, CenterSession session, CenterPlaybackStatus status) {
        render(menu, session, status, MusicCenterGuiConfig.defaults());
    }

    private void render(MusicCenterMenu menu, CenterSession session, CenterPlaybackStatus status,
                        MusicCenterGuiConfig config) {
        when(playback.status(centerId)).thenReturn(Optional.of(status));
        MusicCenterMenuManager.render(menu, player, session, playback, QUIET_LOGGER, Set.of(), config);
    }

    private void assertControlMatches(MusicCenterMenu menu, int slot, MusicCenterGuiConfig config,
                                      MusicCenterGuiConfig.ControlState state, String stateLabel, String modeLabel,
                                      String title, int position, int total) {
        MusicCenterGuiConfig.ItemTemplate template = config.item(state);
        ItemStack item = menu.getInventory().getItem(slot);
        assertNotNull(item, "Missing control item for " + state.key());
        assertEquals(template.material(), item.getType(), "Material mismatch for " + state.key());
        String expectedName = plainLegacy(template.name()
                .replace("%state%", stateLabel)
                .replace("%mode%", modeLabel)
                .replace("%mode_off%", config.labels().repeatOff())
                .replace("%mode_all%", config.labels().repeatAll())
                .replace("%mode_one%", config.labels().repeatOne()));
        assertEquals(expectedName, plainName(item), "Name mismatch for " + state.key());
        ItemMeta meta = item.getItemMeta();
        assertNotNull(meta);
        MusicCenterGuiConfig.CustomModelDataValue customModelData = template.customModelData();
        if (customModelData == null) {
            assertFalse(meta.hasCustomModelData(), "Unexpected custom model data for " + state.key());
        } else if (customModelData.number() != null) {
            assertTrue(meta.hasCustomModelData(), "Missing custom model data for " + state.key());
            assertEquals(customModelData.number().intValue(), meta.getCustomModelData(),
                    "Custom model data mismatch for " + state.key());
        } else {
            assertTrue(meta.hasCustomModelDataComponent(), "Missing custom model data component for " + state.key());
            assertEquals(customModelData.text(), meta.getCustomModelDataComponent().getStrings().getFirst(),
                    "Custom model data string mismatch for " + state.key());
        }
        assertEquals(template.glint(), glint(item), "Glint mismatch for " + state.key());
        List<String> expectedLore = new ArrayList<>();
        for (String line : template.lore()) {
            if ((line.contains("%title%") && title == null)
                    || ((line.contains("%position%") || line.contains("%total%"))
                    && (position <= 0 || total <= 0))) {
                continue;
            }
            String resolved = line
                    .replace("%state%", stateLabel)
                    .replace("%mode%", modeLabel)
                    .replace("%mode_off%", config.labels().repeatOff())
                    .replace("%mode_all%", config.labels().repeatAll())
                    .replace("%mode_one%", config.labels().repeatOne());
            if (title != null) {
                resolved = resolved.replace("%title%", title);
            }
            if (position > 0 && total > 0) {
                resolved = resolved.replace("%position%", Integer.toString(position))
                        .replace("%total%", Integer.toString(total));
            }
            expectedLore.add(plainLegacy(resolved));
        }
        assertEquals(expectedLore, plainLore(item), "Lore mismatch for " + state.key());
    }

    private static MusicCenterGuiConfig customConfig() {
        MusicCenterGuiConfig defaults = MusicCenterGuiConfig.defaults();
        EnumMap<MusicCenterGuiConfig.ControlState, MusicCenterGuiConfig.ItemTemplate> items =
                new EnumMap<>(MusicCenterGuiConfig.ControlState.class);
        for (MusicCenterGuiConfig.ControlState state : MusicCenterGuiConfig.ControlState.values()) {
            boolean active = state == MusicCenterGuiConfig.ControlState.SHUFFLE_ON
                    || state == MusicCenterGuiConfig.ControlState.REPEAT_ALL
                    || state == MusicCenterGuiConfig.ControlState.REPEAT_ONE;
            items.put(state, new MusicCenterGuiConfig.ItemTemplate(
                    Material.PAPER,
                    "&b" + state.key() + " %state% %mode%",
                    NamespacedKey.fromString("custom:model_" + state.key()),
                    MusicCenterGuiConfig.CustomModelDataValue.number(100 + state.ordinal()),
                    List.of(
                            "&7key=" + state.key(),
                            "&7state=%state%",
                            "&7mode=%mode%",
                            "&7modes=%mode_off%/%mode_all%/%mode_one%",
                            "&7track=%title%",
                            "&7num=%position%/%total%"),
                    active));
        }
        MusicCenterGuiConfig.DiscTemplate disc = new MusicCenterGuiConfig.DiscTemplate(
                Material.PAPER,
                "&dDisc Override",
                NamespacedKey.fromString("custom:disc_model"),
                MusicCenterGuiConfig.CustomModelDataValue.number(777),
                List.of("&7Override singleton"),
                "&ePlaying mark",
                "&cReserved mark",
                List.of("&7Custom hint"),
                true,
                "&cUnknown custom");
        return new MusicCenterGuiConfig("&dCustom Title", defaults.labels(), items, disc);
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

    private DiscRecord customDisc(int slot, String filename) {
        ItemStack stack = new ItemStack(Material.MUSIC_DISC_CAT);
        ItemMeta meta = stack.getItemMeta();
        assertNotNull(meta);
        meta.getPersistentDataContainer().set(new NamespacedKey("customdiscs", "customdisc"),
                PersistentDataType.STRING, filename);
        stack.setItemMeta(meta);
        byte[] bytes = MusicCenterItemCodec.serialize(stack);
        return new DiscRecord(UUID.randomUUID(), centerId, slot, bytes, 1L, 1L);
    }

    private static ItemMetaMock componentMeta(List<Float> floats, List<Boolean> flags, List<String> strings) {
        ItemMetaMock meta = new ItemMetaMock();
        CustomModelDataComponent component = meta.getCustomModelDataComponent();
        component.setFloats(floats);
        component.setFlags(flags);
        component.setStrings(strings);
        meta.setCustomModelDataComponent(component);
        return meta;
    }

    private static String addHint() {
        return "Держи пластинку на курсоре, положи её в фонотеку или нажми Shift+ЛКМ по ней в инвентаре.";
    }

    private static String plainLegacy(String legacyText) {
        return PlainTextComponentSerializer.plainText().serialize(
                LegacyComponentSerializer.legacyAmpersand().deserialize(legacyText));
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
