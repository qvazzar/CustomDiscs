package me.Navoei.customdiscsplugin.musiccenter.bukkit;

import org.bukkit.Material;
import org.bukkit.NamespacedKey;

import javax.annotation.Nullable;
import java.util.ArrayList;
import java.util.Collections;
import java.util.EnumMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;

/**
 * Immutable configuration of the music center GUI. It is shared by all players and does not depend on client locale.
 */
public record MusicCenterGuiConfig(String title, Labels labels, Map<ControlState, ItemTemplate> items,
                                   DiscTemplate disc) {

    public MusicCenterGuiConfig {
        Objects.requireNonNull(title, "title");
        Objects.requireNonNull(labels, "labels");
        Objects.requireNonNull(items, "items");
        Objects.requireNonNull(disc, "disc");
        EnumMap<ControlState, ItemTemplate> copy = new EnumMap<>(ControlState.class);
        for (ControlState state : ControlState.values()) {
            ItemTemplate template = items.get(state);
            if (template == null) {
                throw new IllegalArgumentException("Missing item template for state " + state.key());
            }
            copy.put(state, template);
        }
        items = Collections.unmodifiableMap(copy);
    }

    public ItemTemplate item(ControlState state) {
        return items.get(Objects.requireNonNull(state, "state"));
    }

    public static MusicCenterGuiConfig defaults() {
        Labels labels = new Labels(
                "&aВключено",
                "&cВыключено",
                "Выкл.",
                "Вся очередь",
                "Один трек");
        EnumMap<ControlState, ItemTemplate> items = new EnumMap<>(ControlState.class);
        items.put(ControlState.PREVIOUS, template(Material.ARROW, "&eНазад", false,
                "&7Предыдущая пластинка по кругу. В перемешивании — назад по истории."));
        items.put(ControlState.NEXT, template(Material.ARROW, "&eДалее", false,
                "&7Следующая пластинка по кругу. В перемешивании — вперёд по истории, затем случайная."));
        String addHint = "&7Держи пластинку на курсоре, положи её в фонотеку или нажми Shift+ЛКМ по ней в инвентаре.";
        items.put(ControlState.PLAY, template(Material.LIME_DYE, "&aПуск", false,
                "&7Трек: &f%title%",
                "&7Номер: &f%position%&7/&f%total%",
                "&7Запустить воспроизведение с выбранной пластинки.",
                addHint));
        items.put(ControlState.STOP, template(Material.RED_DYE, "&cСтоп", false,
                "&7Трек: &f%title%",
                "&7Номер: &f%position%&7/&f%total%",
                "&7Остановить воспроизведение без смены пластинки.",
                addHint));
        items.put(ControlState.SHUFFLE_OFF, template(Material.SPECTRAL_ARROW, "&eПеремешивание: %state%", false,
                "&7Переключить случайный порядок."));
        items.put(ControlState.SHUFFLE_ON, template(Material.SPECTRAL_ARROW, "&eПеремешивание: %state%", true,
                "&7Переключить случайный порядок."));
        items.put(ControlState.REPEAT_OFF, template(Material.COMPARATOR, "&eПовтор", false,
                "&7%mode_off%",
                "&7%mode_all%",
                "&7%mode_one%",
                "&7Изменить режим повтора."));
        items.put(ControlState.REPEAT_ALL, template(Material.COMPARATOR, "&eПовтор", true,
                "&7%mode_off%",
                "&a> %mode_all%",
                "&7%mode_one%",
                "&7Изменить режим повтора."));
        items.put(ControlState.REPEAT_ONE, template(Material.COMPARATOR, "&eПовтор", true,
                "&7%mode_off%",
                "&7%mode_all%",
                "&a> %mode_one%",
                "&7Изменить режим повтора."));
        DiscTemplate disc = new DiscTemplate(
                null,
                null,
                null,
                null,
                List.of(),
                "&6Сейчас играет",
                "&cЗарезервировано другим игроком.",
                List.of(
                        "&7ЛКМ: взять, положить или обменять.",
                        "&7ПКМ: запустить пластинку или положить её.",
                        "&7Shift+ЛКМ: переместить пластинку.",
                        "&7Нажми Q: выбросить пластинку."),
                true,
                "Неизвестный трек");
        return new MusicCenterGuiConfig("&8Музыкальный центр", labels, items, disc);
    }

    private static ItemTemplate template(Material material, String name, boolean glint, String... lore) {
        return new ItemTemplate(material, name, null, null, List.of(lore), glint);
    }

    public enum ControlState {
        PREVIOUS("previous"),
        NEXT("next"),
        PLAY("play"),
        STOP("stop"),
        SHUFFLE_OFF("shuffle_off"),
        SHUFFLE_ON("shuffle_on"),
        REPEAT_OFF("repeat_off"),
        REPEAT_ALL("repeat_all"),
        REPEAT_ONE("repeat_one");

        private final String key;

        ControlState(String key) {
            this.key = key;
        }

        public String key() {
            return key;
        }
    }

    public record Labels(String modeEnabled, String modeDisabled, String repeatOff, String repeatAll,
                         String repeatOne) {
        public Labels {
            Objects.requireNonNull(modeEnabled, "modeEnabled");
            Objects.requireNonNull(modeDisabled, "modeDisabled");
            Objects.requireNonNull(repeatOff, "repeatOff");
            Objects.requireNonNull(repeatAll, "repeatAll");
            Objects.requireNonNull(repeatOne, "repeatOne");
        }
    }

    /**
     * Custom model data override configured in YAML. Unquoted integers keep float component data, while quoted or
     * arbitrary strings are stored in the component string list.
     */
    public record CustomModelDataValue(@Nullable Integer number, @Nullable String text) {
        public CustomModelDataValue {
            if ((number == null) == (text == null)) {
                throw new IllegalArgumentException("Exactly one custom model data value is required");
            }
        }

        public static CustomModelDataValue number(int value) {
            return new CustomModelDataValue(value, null);
        }

        public static CustomModelDataValue text(String value) {
            Objects.requireNonNull(value, "value");
            return new CustomModelDataValue(null, value);
        }
    }

    public record ItemTemplate(Material material, String name, @Nullable NamespacedKey itemModel,
                               @Nullable CustomModelDataValue customModelData, List<String> lore, boolean glint) {
        public ItemTemplate {
            Objects.requireNonNull(material, "material");
            Objects.requireNonNull(name, "name");
            Objects.requireNonNull(lore, "lore");
            lore = List.copyOf(new ArrayList<>(lore));
        }
    }

    public record DiscTemplate(@Nullable Material material, @Nullable String name, @Nullable NamespacedKey itemModel,
                               @Nullable CustomModelDataValue customModelData, List<String> lore, String currentMark,
                               String reservedMark, List<String> hints, boolean currentGlint, String unknownTitle) {
        public DiscTemplate {
            Objects.requireNonNull(lore, "lore");
            Objects.requireNonNull(currentMark, "currentMark");
            Objects.requireNonNull(reservedMark, "reservedMark");
            Objects.requireNonNull(hints, "hints");
            Objects.requireNonNull(unknownTitle, "unknownTitle");
            lore = List.copyOf(new ArrayList<>(lore));
            hints = List.copyOf(new ArrayList<>(hints));
        }
    }
}
