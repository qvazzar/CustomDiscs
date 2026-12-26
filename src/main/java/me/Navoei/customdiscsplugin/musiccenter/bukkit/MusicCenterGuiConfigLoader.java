package me.Navoei.customdiscsplugin.musiccenter.bukkit;

import org.bukkit.Material;
import org.bukkit.NamespacedKey;
import org.bukkit.configuration.ConfigurationSection;
import org.bukkit.configuration.InvalidConfigurationException;
import org.bukkit.configuration.file.YamlConfiguration;

import javax.annotation.Nullable;
import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.EnumMap;
import java.util.List;
import java.util.Objects;
import java.util.function.Supplier;
import java.util.logging.Logger;

/**
 * Loads music-center-gui.yml from disk. A missing file is created from the bundled resource. Invalid files are never
 * overwritten: the loader logs the problems and keeps the last successfully loaded configuration or built-in defaults.
 */
public final class MusicCenterGuiConfigLoader {

    public static final String FILE_NAME = "music-center-gui.yml";

    private final Path file;
    private final Logger logger;
    private final Supplier<InputStream> defaultResource;
    @Nullable
    private MusicCenterGuiConfig lastGood;

    public MusicCenterGuiConfigLoader(File file, Logger logger, Supplier<InputStream> defaultResource) {
        this(file.toPath(), logger, defaultResource);
    }

    public MusicCenterGuiConfigLoader(Path file, Logger logger, Supplier<InputStream> defaultResource) {
        this.file = Objects.requireNonNull(file, "file");
        this.logger = Objects.requireNonNull(logger, "logger");
        this.defaultResource = Objects.requireNonNull(defaultResource, "defaultResource");
    }

    public MusicCenterGuiConfig load() {
        try {
            if (Files.notExists(file)) {
                createDefaultFile();
            }
            if (Files.notExists(file)) {
                logger.warning("Music center GUI config " + FILE_NAME + " is missing and could not be created; "
                        + fallbackDescription());
                return fallback();
            }
            String content = Files.readString(file, StandardCharsets.UTF_8);
            YamlConfiguration yaml = new YamlConfiguration();
            try {
                yaml.loadFromString(content);
            } catch (InvalidConfigurationException e) {
                logger.warning("Failed to parse " + FILE_NAME + ": " + e.getMessage() + "; "
                        + fallbackDescription() + ", the file was left unchanged");
                return fallback();
            }
            List<String> errors = new ArrayList<>();
            MusicCenterGuiConfig config = parse(yaml, errors);
            if (!errors.isEmpty()) {
                for (String error : errors) {
                    logger.warning("Invalid " + FILE_NAME + ": " + error);
                }
                logger.warning(FILE_NAME + " was left unchanged; " + fallbackDescription());
                return fallback();
            }
            lastGood = config;
            return config;
        } catch (IOException e) {
            logger.warning("Failed to read " + FILE_NAME + ": " + e.getMessage() + "; " + fallbackDescription());
            return fallback();
        } catch (RuntimeException e) {
            logger.warning("Failed to load " + FILE_NAME + ": " + e.getMessage() + "; " + fallbackDescription());
            return fallback();
        }
    }

    private void createDefaultFile() {
        try {
            Path parent = file.getParent();
            if (parent != null) {
                Files.createDirectories(parent);
            }
            InputStream resource = defaultResource.get();
            if (resource == null) {
                logger.warning("Bundled " + FILE_NAME + " resource is missing; using built-in defaults");
                return;
            }
            try (InputStream input = resource) {
                Files.copy(input, file);
            }
            logger.info("Created default " + FILE_NAME);
        } catch (IOException | RuntimeException e) {
            logger.warning("Failed to create default " + FILE_NAME + ": " + e.getMessage());
        }
    }

    private MusicCenterGuiConfig fallback() {
        return lastGood != null ? lastGood : MusicCenterGuiConfig.defaults();
    }

    private String fallbackDescription() {
        return lastGood != null ? "keeping the last working configuration" : "using built-in defaults";
    }

    private MusicCenterGuiConfig parse(ConfigurationSection root, List<String> errors) {
        MusicCenterGuiConfig defaults = MusicCenterGuiConfig.defaults();
        String title = readString(root, "title", defaults.title(), "title", errors);
        MusicCenterGuiConfig.Labels defaultLabels = defaults.labels();
        MusicCenterGuiConfig.Labels labels = new MusicCenterGuiConfig.Labels(
                readString(root, "labels.mode_enabled", defaultLabels.modeEnabled(),
                        "labels.mode_enabled", errors),
                readString(root, "labels.mode_disabled", defaultLabels.modeDisabled(),
                        "labels.mode_disabled", errors),
                readString(root, "labels.repeat_off", defaultLabels.repeatOff(),
                        "labels.repeat_off", errors),
                readString(root, "labels.repeat_all", defaultLabels.repeatAll(),
                        "labels.repeat_all", errors),
                readString(root, "labels.repeat_one", defaultLabels.repeatOne(),
                        "labels.repeat_one", errors));

        ConfigurationSection itemsSection = readSection(root, "items", "items", errors);
        EnumMap<MusicCenterGuiConfig.ControlState, MusicCenterGuiConfig.ItemTemplate> items =
                new EnumMap<>(MusicCenterGuiConfig.ControlState.class);
        for (MusicCenterGuiConfig.ControlState state : MusicCenterGuiConfig.ControlState.values()) {
            String base = "items." + state.key();
            ConfigurationSection section = itemsSection == null
                    ? null : readSection(itemsSection, state.key(), base, errors);
            items.put(state, readItem(section, base, defaults.item(state), errors));
        }

        ConfigurationSection discSection = readSection(root, "disc", "disc", errors);
        MusicCenterGuiConfig.DiscTemplate disc = readDisc(discSection, defaults.disc(), errors);
        return new MusicCenterGuiConfig(title, labels, items, disc);
    }

    @Nullable
    private ConfigurationSection readSection(ConfigurationSection parent, String path, String fullPath,
                                             List<String> errors) {
        if (!parent.contains(path)) {
            return null;
        }
        Object raw = parent.get(path);
        if (raw == null) {
            return null;
        }
        if (raw instanceof ConfigurationSection section) {
            return section;
        }
        errors.add(fullPath + " must be a section");
        return null;
    }

    private MusicCenterGuiConfig.ItemTemplate readItem(@Nullable ConfigurationSection section, String base,
                                                       MusicCenterGuiConfig.ItemTemplate defaults,
                                                       List<String> errors) {
        if (section == null) {
            return defaults;
        }
        return new MusicCenterGuiConfig.ItemTemplate(
                readMaterial(section, "material", defaults.material(), base + ".material", errors),
                readString(section, "name", defaults.name(), base + ".name", errors),
                readItemModel(section, "item_model", defaults.itemModel(), base + ".item_model", errors),
                readCustomModelData(section, "custom_model_data", defaults.customModelData(),
                        base + ".custom_model_data", errors),
                readLore(section, "lore", defaults.lore(), base + ".lore", errors),
                readBoolean(section, "glint", defaults.glint(), base + ".glint", errors));
    }

    private MusicCenterGuiConfig.DiscTemplate readDisc(@Nullable ConfigurationSection section,
                                                       MusicCenterGuiConfig.DiscTemplate defaults,
                                                       List<String> errors) {
        if (section == null) {
            return defaults;
        }
        return new MusicCenterGuiConfig.DiscTemplate(
                readOptionalMaterial(section, "material", defaults.material(), "disc.material", errors),
                readOptionalString(section, "name", defaults.name(), "disc.name", errors),
                readItemModel(section, "item_model", defaults.itemModel(), "disc.item_model", errors),
                readCustomModelData(section, "custom_model_data", defaults.customModelData(),
                        "disc.custom_model_data", errors),
                readLore(section, "lore", defaults.lore(), "disc.lore", errors),
                readString(section, "current_mark", defaults.currentMark(), "disc.current_mark", errors),
                readString(section, "reserved_mark", defaults.reservedMark(), "disc.reserved_mark", errors),
                readLore(section, "hints", defaults.hints(), "disc.hints", errors),
                readBoolean(section, "current_glint", defaults.currentGlint(),
                        "disc.current_glint", errors),
                readString(section, "unknown_title", defaults.unknownTitle(), "disc.unknown_title", errors));
    }

    private String readString(ConfigurationSection section, String path, String defaultValue, String fullPath,
                              List<String> errors) {
        if (!section.contains(path)) {
            return defaultValue;
        }
        Object raw = section.get(path);
        if (raw instanceof String value) {
            return value;
        }
        errors.add(fullPath + " must be a string");
        return defaultValue;
    }

    @Nullable
    private String readOptionalString(ConfigurationSection section, String path, @Nullable String defaultValue,
                                      String fullPath, List<String> errors) {
        if (!section.contains(path)) {
            return defaultValue;
        }
        Object raw = section.get(path);
        if (raw == null) {
            return null;
        }
        if (raw instanceof String value) {
            return value.trim().isEmpty() ? null : value;
        }
        errors.add(fullPath + " must be a string");
        return defaultValue;
    }

    private Material readMaterial(ConfigurationSection section, String path, Material defaultValue, String fullPath,
                                  List<String> errors) {
        if (!section.contains(path)) {
            return defaultValue;
        }
        Object raw = section.get(path);
        if (!(raw instanceof String value)) {
            errors.add(fullPath + " must be an item material name");
            return defaultValue;
        }
        String name = value.trim();
        if (name.isEmpty()) {
            errors.add(fullPath + " must not be empty");
            return defaultValue;
        }
        Material material = Material.matchMaterial(name);
        if (material == null || material.isAir() || !material.isItem()) {
            errors.add(fullPath + " '" + value + "' is not a valid item material");
            return defaultValue;
        }
        return material;
    }

    @Nullable
    private Material readOptionalMaterial(ConfigurationSection section, String path, @Nullable Material defaultValue,
                                          String fullPath, List<String> errors) {
        if (!section.contains(path)) {
            return defaultValue;
        }
        Object raw = section.get(path);
        if (raw == null) {
            return null;
        }
        if (!(raw instanceof String value)) {
            errors.add(fullPath + " must be an item material name");
            return defaultValue;
        }
        String name = value.trim();
        if (name.isEmpty()) {
            return null;
        }
        Material material = Material.matchMaterial(name);
        if (material == null || material.isAir() || !material.isItem()) {
            errors.add(fullPath + " '" + value + "' is not a valid item material");
            return defaultValue;
        }
        return material;
    }

    @Nullable
    private NamespacedKey readItemModel(ConfigurationSection section, String path,
                                        @Nullable NamespacedKey defaultValue, String fullPath,
                                        List<String> errors) {
        if (!section.contains(path)) {
            return defaultValue;
        }
        Object raw = section.get(path);
        if (raw == null) {
            return null;
        }
        if (!(raw instanceof String value)) {
            errors.add(fullPath + " must be a namespaced key string");
            return defaultValue;
        }
        String key = value.trim();
        if (key.isEmpty()) {
            return null;
        }
        try {
            NamespacedKey parsed = NamespacedKey.fromString(key);
            if (parsed == null) {
                errors.add(fullPath + " '" + value + "' is not a valid namespaced key");
                return defaultValue;
            }
            return parsed;
        } catch (RuntimeException e) {
            errors.add(fullPath + " '" + value + "' is not a valid namespaced key");
            return defaultValue;
        }
    }

    @Nullable
    private Integer readCustomModelData(ConfigurationSection section, String path, @Nullable Integer defaultValue,
                                        String fullPath, List<String> errors) {
        if (!section.contains(path)) {
            return defaultValue;
        }
        Object raw = section.get(path);
        if (raw == null) {
            return null;
        }
        if (raw instanceof Integer value) {
            return value;
        }
        if (raw instanceof Number value) {
            double number = value.doubleValue();
            if (!Double.isFinite(number) || number != Math.rint(number)
                    || number < Integer.MIN_VALUE || number > Integer.MAX_VALUE) {
                errors.add(fullPath + " must be an integer");
                return defaultValue;
            }
            return (int) number;
        }
        if (raw instanceof String value) {
            String trimmed = value.trim();
            if (trimmed.isEmpty()) {
                return null;
            }
            try {
                return Integer.parseInt(trimmed);
            } catch (NumberFormatException e) {
                errors.add(fullPath + " must be an integer");
                return defaultValue;
            }
        }
        errors.add(fullPath + " must be an integer");
        return defaultValue;
    }

    private List<String> readLore(ConfigurationSection section, String path, List<String> defaultValue,
                                  String fullPath, List<String> errors) {
        if (!section.contains(path)) {
            return defaultValue;
        }
        Object raw = section.get(path);
        if (!(raw instanceof List<?> list)) {
            errors.add(fullPath + " must be a list of strings");
            return defaultValue;
        }
        List<String> result = new ArrayList<>(list.size());
        for (int index = 0; index < list.size(); index++) {
            Object entry = list.get(index);
            if (entry instanceof String line) {
                result.add(line);
            } else {
                errors.add(fullPath + "." + index + " must be a string");
            }
        }
        return List.copyOf(result);
    }

    private boolean readBoolean(ConfigurationSection section, String path, boolean defaultValue, String fullPath,
                                List<String> errors) {
        if (!section.contains(path)) {
            return defaultValue;
        }
        Object raw = section.get(path);
        if (raw instanceof Boolean value) {
            return value;
        }
        errors.add(fullPath + " must be true or false");
        return defaultValue;
    }
}
