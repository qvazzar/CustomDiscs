package me.Navoei.customdiscsplugin.musiccenter.bukkit;

import org.bukkit.Material;
import org.bukkit.NamespacedKey;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.mockbukkit.mockbukkit.MockBukkit;

import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.function.Supplier;
import java.util.logging.Handler;
import java.util.logging.Level;
import java.util.logging.LogRecord;
import java.util.logging.Logger;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

class MusicCenterGuiConfigLoaderTest {

    @TempDir
    Path tempDir;

    @BeforeEach
    void setUp() {
        MockBukkit.mock();
    }

    @AfterEach
    void tearDown() {
        MockBukkit.unmock();
    }

    @Test
    void load_missingFile_createsCommentedDefaultMatchingBuiltIn() throws IOException {
        Path file = tempDir.resolve("music-center-gui.yml");
        Logger logger = quietLogger();

        MusicCenterGuiConfig config = loader(file, logger).load();

        assertTrue(Files.exists(file));
        String content = Files.readString(file, StandardCharsets.UTF_8);
        assertTrue(content.contains("#"));
        assertTrue(content.contains("title:"));
        assertTrue(content.contains("previous:"));
        assertTrue(content.contains("repeat_one:"));
        assertEquals(MusicCenterGuiConfig.defaults(), config);

        MusicCenterGuiConfig reloaded = loader(file, logger).load();
        assertEquals(config, reloaded);
        assertEquals(content, Files.readString(file, StandardCharsets.UTF_8));
    }

    @Test
    void load_customFile_parsesAllItemAndDiscFieldsWithoutRewriting() throws IOException {
        Path file = tempDir.resolve("music-center-gui.yml");
        String yaml = customYaml("&dLoader Title");
        Files.writeString(file, yaml, StandardCharsets.UTF_8);
        Logger logger = quietLogger();

        MusicCenterGuiConfig config = loader(file, logger).load();

        assertEquals("&dLoader Title", config.title());
        assertEquals(new MusicCenterGuiConfig.Labels("&aON", "&cOFF", "R0", "RA", "R1"), config.labels());
        for (MusicCenterGuiConfig.ControlState state : MusicCenterGuiConfig.ControlState.values()) {
            MusicCenterGuiConfig.ItemTemplate item = config.item(state);
            String key = state.key();
            assertEquals(Material.PAPER, item.material(), key);
            assertEquals("&bName " + key, item.name(), key);
            assertEquals(NamespacedKey.fromString("custom:" + key + "_model"), item.itemModel(), key);
            assertEquals(MusicCenterGuiConfig.CustomModelDataValue.number(500 + state.ordinal()),
                    item.customModelData(), key);
            assertEquals(List.of("&7Lore " + key + " 1", "&7Lore " + key + " 2"), item.lore(), key);
            assertEquals(state.ordinal() % 2 == 0, item.glint(), key);
            assertNotNull(item.itemModel(), key);
        }
        MusicCenterGuiConfig.DiscTemplate disc = config.disc();
        assertEquals(Material.PAPER, disc.material());
        assertEquals("&dDisc Override", disc.name());
        assertEquals(NamespacedKey.fromString("custom:disc_model"), disc.itemModel());
        assertEquals(MusicCenterGuiConfig.CustomModelDataValue.number(777), disc.customModelData());
        assertEquals(List.of("Disc lore 1", "Disc lore 2"), disc.lore());
        assertEquals("CM", disc.currentMark());
        assertEquals("RM", disc.reservedMark());
        assertEquals(List.of("H1", "H2"), disc.hints());
        assertFalse(disc.currentGlint());
        assertEquals("UT", disc.unknownTitle());
        assertEquals(yaml, Files.readString(file, StandardCharsets.UTF_8));
    }

    @Test
    void load_emptyOptionalFields_areAcceptedAndMissingSectionsUseDefaults() throws IOException {
        Path file = tempDir.resolve("music-center-gui.yml");
        Files.writeString(file, """
                title: '&8Only Title'
                items:
                  play:
                    material: ARROW
                    name: 'Play name'
                    item_model: ''
                    custom_model_data:
                    lore: []
                disc:
                  material: ''
                  name: ''
                  item_model: ''
                  custom_model_data:
                  lore: []
                """, StandardCharsets.UTF_8);
        Logger logger = quietLogger();

        MusicCenterGuiConfig config = loader(file, logger).load();
        MusicCenterGuiConfig defaults = MusicCenterGuiConfig.defaults();

        assertEquals("&8Only Title", config.title());
        MusicCenterGuiConfig.ItemTemplate play = config.item(MusicCenterGuiConfig.ControlState.PLAY);
        assertEquals(Material.ARROW, play.material());
        assertEquals("Play name", play.name());
        assertNull(play.itemModel());
        assertNull(play.customModelData());
        assertEquals(List.of(), play.lore());
        assertFalse(play.glint());
        assertEquals(defaults.item(MusicCenterGuiConfig.ControlState.PREVIOUS),
                config.item(MusicCenterGuiConfig.ControlState.PREVIOUS));
        assertNull(config.disc().material());
        assertNull(config.disc().name());
        assertNull(config.disc().itemModel());
        assertNull(config.disc().customModelData());
        assertEquals(List.of(), config.disc().lore());
        assertEquals(defaults.disc().hints(), config.disc().hints());
        assertEquals(defaults.disc().unknownTitle(), config.disc().unknownTitle());
        assertTrue(loggerWarnings(logger).isEmpty());
    }


    @Test
    void load_stringCustomModelData_keepsYamlTypeWithoutConvertingNumbersOrKeys() throws IOException {
        Path file = tempDir.resolve("music-center-gui.yml");
        Files.writeString(file, """
                items:
                  previous:
                    custom_model_data: 1000
                  next:
                    custom_model_data: '1008'
                  play:
                    custom_model_data: 'model:custom'
                  stop:
                    custom_model_data: '1'
                disc:
                  custom_model_data: '1008'
                """, StandardCharsets.UTF_8);
        Logger logger = quietLogger();

        MusicCenterGuiConfig config = loader(file, logger).load();

        assertEquals(MusicCenterGuiConfig.CustomModelDataValue.number(1000),
                config.item(MusicCenterGuiConfig.ControlState.PREVIOUS).customModelData());
        assertEquals(MusicCenterGuiConfig.CustomModelDataValue.text("1008"),
                config.item(MusicCenterGuiConfig.ControlState.NEXT).customModelData());
        assertEquals(MusicCenterGuiConfig.CustomModelDataValue.text("model:custom"),
                config.item(MusicCenterGuiConfig.ControlState.PLAY).customModelData());
        assertEquals(MusicCenterGuiConfig.CustomModelDataValue.text("1"),
                config.item(MusicCenterGuiConfig.ControlState.STOP).customModelData());
        assertEquals(MusicCenterGuiConfig.CustomModelDataValue.text("1008"),
                config.disc().customModelData());
        assertTrue(loggerWarnings(logger).isEmpty());
    }

    @Test
    void load_invalidCustomModelDataTypes_rejectsAllAndKeepsLastWorkingVersion() throws IOException {
        Path file = tempDir.resolve("music-center-gui.yml");
        Files.writeString(file, customYaml("Good"), StandardCharsets.UTF_8);
        Logger logger = recordingLogger();
        MusicCenterGuiConfigLoader loader = loader(file, logger);
        MusicCenterGuiConfig good = loader.load();

        String invalid = customYaml("BrokenTypes")
                .replace("custom_model_data: 500", "custom_model_data: true")
                .replace("custom_model_data: 501", "custom_model_data: 1.5")
                .replace("custom_model_data: 502", "custom_model_data: {a: b}")
                .replace("custom_model_data: 503", "custom_model_data: [1]")
                .replace("custom_model_data: 777", "custom_model_data: false");
        Files.writeString(file, invalid, StandardCharsets.UTF_8);

        assertEquals(good, loader.load());
        List<String> warnings = loggerWarnings(logger);
        assertTrue(warnings.stream().anyMatch(line -> line.contains("items.previous.custom_model_data")));
        assertTrue(warnings.stream().anyMatch(line -> line.contains("items.next.custom_model_data")));
        assertTrue(warnings.stream().anyMatch(line -> line.contains("items.play.custom_model_data")));
        assertTrue(warnings.stream().anyMatch(line -> line.contains("items.stop.custom_model_data")));
        assertTrue(warnings.stream().anyMatch(line -> line.contains("disc.custom_model_data")));
        assertTrue(warnings.stream().allMatch(line -> !line.contains("NullPointerException")));
    }

    @Test
    void load_reloadSwitchingCustomModelDataType_returnsCurrentValues() throws IOException {
        Path file = tempDir.resolve("music-center-gui.yml");
        MusicCenterGuiConfigLoader loader = loader(file, quietLogger());

        Files.writeString(file,
                customYaml("String").replace("custom_model_data: 500", "custom_model_data: '1008'"),
                StandardCharsets.UTF_8);
        MusicCenterGuiConfig stringConfig = loader.load();
        assertEquals(MusicCenterGuiConfig.CustomModelDataValue.text("1008"),
                stringConfig.item(MusicCenterGuiConfig.ControlState.PREVIOUS).customModelData());

        Files.writeString(file,
                customYaml("Number").replace("custom_model_data: 500", "custom_model_data: 1008"),
                StandardCharsets.UTF_8);
        MusicCenterGuiConfig numberConfig = loader.load();
        assertEquals(MusicCenterGuiConfig.CustomModelDataValue.number(1008),
                numberConfig.item(MusicCenterGuiConfig.ControlState.PREVIOUS).customModelData());

        Files.writeString(file,
                customYaml("Empty").replace("custom_model_data: 500", "custom_model_data:"),
                StandardCharsets.UTF_8);
        MusicCenterGuiConfig emptyConfig = loader.load();
        assertNull(emptyConfig.item(MusicCenterGuiConfig.ControlState.PREVIOUS).customModelData());
    }

    @Test
    void load_reloadAfterEditingFile_returnsNewValues() throws IOException {
        Path file = tempDir.resolve("music-center-gui.yml");
        Files.writeString(file, customYaml("First"), StandardCharsets.UTF_8);
        MusicCenterGuiConfigLoader loader = loader(file, quietLogger());

        MusicCenterGuiConfig first = loader.load();
        assertEquals("First", first.title());

        String secondYaml = customYaml("Second");
        Files.writeString(file, secondYaml, StandardCharsets.UTF_8);
        MusicCenterGuiConfig second = loader.load();

        assertEquals("Second", second.title());
        assertEquals(secondYaml, Files.readString(file, StandardCharsets.UTF_8));
    }

    @Test
    void load_brokenYamlAfterGood_keepsLastWorkingVersionAndLeavesFileUntouched() throws IOException {
        Path file = tempDir.resolve("music-center-gui.yml");
        Files.writeString(file, customYaml("Good"), StandardCharsets.UTF_8);
        Logger logger = recordingLogger();
        MusicCenterGuiConfigLoader loader = loader(file, logger);
        MusicCenterGuiConfig good = loader.load();

        String broken = "items: [unclosed\n";
        Files.writeString(file, broken, StandardCharsets.UTF_8);
        MusicCenterGuiConfig fallback = loader.load();

        assertEquals(good, fallback);
        assertEquals("Good", fallback.title());
        assertEquals(broken, Files.readString(file, StandardCharsets.UTF_8));
        assertTrue(loggerWarnings(logger).stream().anyMatch(line -> line.contains("music-center-gui.yml")));
        assertTrue(loggerWarnings(logger).stream().anyMatch(line -> line.contains("last working")));
    }

    @Test
    void load_invalidFieldAfterGood_keepsLastWorkingVersionAndReportsField() throws IOException {
        Path file = tempDir.resolve("music-center-gui.yml");
        Files.writeString(file, customYaml("Good"), StandardCharsets.UTF_8);
        Logger logger = recordingLogger();
        MusicCenterGuiConfigLoader loader = loader(file, logger);
        MusicCenterGuiConfig good = loader.load();

        String invalid = customYaml("BrokenField")
                .replace("material: PAPER\n    name: '&bName play'",
                        "material: NOT_A_REAL_MATERIAL\n    name: '&bName play'")
                .replace("item_model: 'custom:next_model'", "item_model: 'Not A Key!'")
                .replace("custom_model_data: 503", "custom_model_data: [1, 2]");
        Files.writeString(file, invalid, StandardCharsets.UTF_8);
        MusicCenterGuiConfig fallback = loader.load();

        assertEquals(good, fallback);
        assertEquals(invalid, Files.readString(file, StandardCharsets.UTF_8));
        List<String> warnings = loggerWarnings(logger);
        assertTrue(warnings.stream().anyMatch(line -> line.contains("items.play.material")));
        assertTrue(warnings.stream().anyMatch(line -> line.contains("items.next.item_model")));
        assertTrue(warnings.stream().anyMatch(line -> line.contains("items.stop.custom_model_data")));
        assertTrue(warnings.stream().anyMatch(line -> line.contains("left unchanged")));
    }

    @Test
    void load_invalidYamlWithoutLastGood_usesBuiltInDefaultsAndLeavesFileUntouched() throws IOException {
        Path file = tempDir.resolve("music-center-gui.yml");
        String broken = "title: [broken\n";
        Files.writeString(file, broken, StandardCharsets.UTF_8);
        Logger logger = recordingLogger();

        MusicCenterGuiConfig config = loader(file, logger).load();

        assertEquals(MusicCenterGuiConfig.defaults(), config);
        assertEquals(broken, Files.readString(file, StandardCharsets.UTF_8));
        assertTrue(loggerWarnings(logger).stream().anyMatch(line -> line.contains("built-in defaults")));
    }

    @Test
    void load_invalidFieldWithoutLastGood_usesBuiltInDefaultsAndLeavesFileUntouched() throws IOException {
        Path file = tempDir.resolve("music-center-gui.yml");
        String invalid = customYaml("Invalid")
                .replace("item_model: 'custom:disc_model'", "item_model: 'Not A Key!'");
        Files.writeString(file, invalid, StandardCharsets.UTF_8);
        Logger logger = recordingLogger();

        MusicCenterGuiConfig config = loader(file, logger).load();

        assertEquals(MusicCenterGuiConfig.defaults(), config);
        assertEquals(invalid, Files.readString(file, StandardCharsets.UTF_8));
        List<String> warnings = loggerWarnings(logger);
        assertTrue(warnings.stream().anyMatch(line -> line.contains("disc.item_model")));
    }

    @Test
    void load_validAfterFailure_updatesLastWorkingVersionForNextFailure() throws IOException {
        Path file = tempDir.resolve("music-center-gui.yml");
        Files.writeString(file, customYaml("Initial"), StandardCharsets.UTF_8);
        Logger logger = recordingLogger();
        MusicCenterGuiConfigLoader loader = loader(file, logger);

        MusicCenterGuiConfig initial = loader.load();
        assertEquals("Initial", initial.title());

        Files.writeString(file, "items: [broken\n", StandardCharsets.UTF_8);
        assertEquals(initial, loader.load());

        Files.writeString(file, customYaml("Recovered"), StandardCharsets.UTF_8);
        MusicCenterGuiConfig recovered = loader.load();
        assertEquals("Recovered", recovered.title());

        Files.writeString(file, "title: [broken\n", StandardCharsets.UTF_8);
        assertEquals(recovered, loader.load());
        assertEquals("Recovered", loader.load().title());
    }

    private MusicCenterGuiConfigLoader loader(Path file, Logger logger) {
        Supplier<InputStream> resource = () -> MusicCenterGuiConfigLoaderTest.class
                .getResourceAsStream("/music-center-gui.yml");
        return new MusicCenterGuiConfigLoader(file, logger, resource);
    }

    private static String customYaml(String title) {
        StringBuilder yaml = new StringBuilder();
        yaml.append("title: '").append(title).append("'\n");
        yaml.append("labels:\n");
        yaml.append("  mode_enabled: '&aON'\n");
        yaml.append("  mode_disabled: '&cOFF'\n");
        yaml.append("  repeat_off: 'R0'\n");
        yaml.append("  repeat_all: 'RA'\n");
        yaml.append("  repeat_one: 'R1'\n");
        yaml.append("items:\n");
        int index = 0;
        for (MusicCenterGuiConfig.ControlState state : MusicCenterGuiConfig.ControlState.values()) {
            String key = state.key();
            yaml.append("  ").append(key).append(":\n");
            yaml.append("    material: PAPER\n");
            yaml.append("    name: '&bName ").append(key).append("'\n");
            yaml.append("    item_model: 'custom:").append(key).append("_model'\n");
            yaml.append("    custom_model_data: ").append(500 + index).append('\n');
            yaml.append("    lore:\n");
            yaml.append("      - '&7Lore ").append(key).append(" 1'\n");
            yaml.append("      - '&7Lore ").append(key).append(" 2'\n");
            yaml.append("    glint: ").append(index % 2 == 0).append('\n');
            index++;
        }
        yaml.append("disc:\n");
        yaml.append("  material: 'paper'\n");
        yaml.append("  name: '&dDisc Override'\n");
        yaml.append("  item_model: 'custom:disc_model'\n");
        yaml.append("  custom_model_data: 777\n");
        yaml.append("  lore:\n");
        yaml.append("    - 'Disc lore 1'\n");
        yaml.append("    - 'Disc lore 2'\n");
        yaml.append("  current_mark: 'CM'\n");
        yaml.append("  reserved_mark: 'RM'\n");
        yaml.append("  hints:\n");
        yaml.append("    - 'H1'\n");
        yaml.append("    - 'H2'\n");
        yaml.append("  current_glint: false\n");
        yaml.append("  unknown_title: 'UT'\n");
        return yaml.toString();
    }

    private static Logger recordingLogger() {
        Logger logger = Logger.getLogger("musiccenter-gui-loader-test-" + UUID.randomUUID());
        logger.setUseParentHandlers(false);
        logger.setLevel(Level.ALL);
        logger.addHandler(new RecordingHandler());
        return logger;
    }

    private static Logger quietLogger() {
        Logger logger = recordingLogger();
        logger.setLevel(Level.OFF);
        return logger;
    }

    private static List<String> loggerWarnings(Logger logger) {
        List<String> warnings = new ArrayList<>();
        for (Handler handler : logger.getHandlers()) {
            if (handler instanceof RecordingHandler recording) {
                for (LogRecord record : recording.records) {
                    if (record.getLevel().intValue() >= Level.WARNING.intValue()) {
                        warnings.add(record.getMessage());
                    }
                }
            }
        }
        return warnings;
    }

    private static final class RecordingHandler extends Handler {
        private final List<LogRecord> records = new ArrayList<>();

        @Override
        public void publish(LogRecord record) {
            records.add(record);
        }

        @Override
        public void flush() {
        }

        @Override
        public void close() {
        }
    }
}
