package me.Navoei.customdiscsplugin.musiccenter.bukkit;

import me.Navoei.customdiscsplugin.CustomDiscs;
import me.Navoei.customdiscsplugin.musiccenter.CenterTrack;
import me.Navoei.customdiscsplugin.musiccenter.CenterTrackProblem;
import me.Navoei.customdiscsplugin.musiccenter.CenterTrackResolver;
import me.Navoei.customdiscsplugin.musiccenter.DiscRecord;
import me.Navoei.customdiscsplugin.musiccenter.TrackResolution;

import io.papermc.paper.datacomponent.DataComponentTypes;
import io.papermc.paper.datacomponent.item.JukeboxPlayable;

import net.kyori.adventure.text.Component;
import net.kyori.adventure.text.TranslatableComponent;
import net.kyori.adventure.text.serializer.plain.PlainTextComponentSerializer;
import net.kyori.adventure.translation.GlobalTranslator;

import org.bukkit.JukeboxSong;
import org.bukkit.NamespacedKey;
import org.bukkit.inventory.ItemStack;
import org.bukkit.inventory.meta.ItemMeta;
import org.bukkit.persistence.PersistentDataContainer;
import org.bukkit.persistence.PersistentDataType;

import java.nio.file.InvalidPathException;
import java.nio.file.Path;
import java.util.List;
import java.util.Locale;
import java.util.Objects;

/**
 * Resolves a stored disc item snapshot into either a CustomDiscs audio file or a vanilla jukebox song.
 * <p>
 * A disc with the CustomDiscs marker is always treated as a custom track, even when its file is missing, so a
 * damaged custom disc is never mistaken for a vanilla record. No file reads happen here; file access is performed by
 * the audio executor when the playback job opens the stream.
 */
public final class MusicCenterTrackResolver implements CenterTrackResolver {

    private static final String CUSTOM_DISC_KEY = "customdisc";
    private static final String RANGE_KEY = "range";

    private final CustomDiscs plugin;
    private final JukeboxSongIdResolver songIdResolver;

    public MusicCenterTrackResolver(CustomDiscs plugin, JukeboxSongIdResolver songIdResolver) {
        this.plugin = Objects.requireNonNull(plugin, "plugin");
        this.songIdResolver = Objects.requireNonNull(songIdResolver, "songIdResolver");
    }

    @Override
    public TrackResolution resolve(DiscRecord disc) {
        Objects.requireNonNull(disc, "disc");
        ItemStack stack;
        try {
            stack = MusicCenterItemCodec.deserialize(disc.itemData());
        } catch (RuntimeException e) {
            return new TrackResolution.Unavailable(CenterTrackProblem.UNSUPPORTED_DISC,
                    "Unknown", "Failed to deserialize item snapshot: " + e.getMessage());
        }
        if (stack == null || stack.getType().isAir()) {
            return new TrackResolution.Unavailable(CenterTrackProblem.UNSUPPORTED_DISC,
                    "Unknown", "Item snapshot is empty");
        }
        ItemMeta meta = stack.getItemMeta();
        NamespacedKey customDiscKey = new NamespacedKey(plugin, CUSTOM_DISC_KEY);
        if (meta != null && meta.getPersistentDataContainer().has(customDiscKey)) {
            String fileName = meta.getPersistentDataContainer().get(customDiscKey, PersistentDataType.STRING);
            String title = resolveTitle(plugin, stack, meta, "Unknown");
            if (fileName == null || fileName.isBlank()) {
                return new TrackResolution.Unavailable(CenterTrackProblem.CUSTOM_FILE_UNAVAILABLE,
                        title, "Empty custom disc filename");
            }
            if (!plugin.isMusicdataPathSafe(fileName)) {
                return new TrackResolution.Unavailable(CenterTrackProblem.CUSTOM_FILE_UNAVAILABLE,
                        title, "Custom disc file path escapes musicdata: " + fileName);
            }
            String extension = getFileExtension(fileName).toLowerCase(Locale.ROOT);
            if (!extension.equals("wav") && !extension.equals("mp3") && !extension.equals("flac")) {
                return new TrackResolution.Unavailable(CenterTrackProblem.CUSTOM_FILE_UNAVAILABLE,
                        title, "Unsupported custom disc file format: " + fileName);
            }
            Path musicDataRoot = Path.of(plugin.getDataFolder().getPath(), "musicdata").toAbsolutePath().normalize();
            Path file;
            try {
                file = musicDataRoot.resolve(fileName).toAbsolutePath().normalize();
            } catch (InvalidPathException e) {
                return new TrackResolution.Unavailable(CenterTrackProblem.CUSTOM_FILE_UNAVAILABLE,
                        title, "Invalid custom disc path: " + e.getMessage());
            }
            if (!file.startsWith(musicDataRoot)) {
                return new TrackResolution.Unavailable(CenterTrackProblem.CUSTOM_FILE_UNAVAILABLE,
                        title, "Custom disc file path escapes musicdata: " + fileName);
            }
            return new TrackResolution.Playable(new CenterTrack.CustomTrack(file, title, resolveRange(meta)));
        }

        String fallbackTitle = resolveTitle(plugin, stack, meta, "Unknown");
        if (!stack.hasData(DataComponentTypes.JUKEBOX_PLAYABLE)) {
            return new TrackResolution.Unavailable(CenterTrackProblem.UNSUPPORTED_DISC,
                    fallbackTitle, "Disc has no custom track marker and no jukebox song");
        }
        JukeboxPlayable playable = stack.getData(DataComponentTypes.JUKEBOX_PLAYABLE);
        if (playable == null || playable.jukeboxSong() == null) {
            return new TrackResolution.Unavailable(CenterTrackProblem.UNSUPPORTED_DISC,
                    fallbackTitle, "Jukebox song component is empty");
        }
        JukeboxSong song = playable.jukeboxSong();
        String title = fallbackTitle;
        float lengthSeconds = song.getLengthInSeconds();
        if (!Float.isFinite(lengthSeconds) || lengthSeconds <= 0f) {
            return new TrackResolution.Unavailable(CenterTrackProblem.VANILLA_UNAVAILABLE,
                    title, "Invalid jukebox song length for " + song.getKey());
        }
        int registryId = songIdResolver.resolveId(song);
        if (registryId < 0) {
            return new TrackResolution.Unavailable(CenterTrackProblem.VANILLA_UNAVAILABLE,
                    title, "Unable to resolve jukebox song registry id for " + song.getKey());
        }
        long durationTicks = Math.max(1L, (long) Math.ceil(lengthSeconds * 20.0d));
        return new TrackResolution.Playable(new CenterTrack.VanillaTrack(
                registryId, durationTicks, title, resolveRange(meta)));
    }

    private float resolveRange(ItemMeta meta) {
        float range = plugin.musicDiscDistance;
        if (meta != null) {
            PersistentDataContainer container = meta.getPersistentDataContainer();
            NamespacedKey rangeKey = new NamespacedKey(plugin, RANGE_KEY);
            Float configured = container.get(rangeKey, PersistentDataType.FLOAT);
            if (configured != null) {
                range = Math.min(configured, plugin.musicDiscMaxDistance);
            }
        }
        if (!Float.isFinite(range) || range <= 0f) {
            range = plugin.musicDiscDistance;
        }
        return range;
    }

    static String resolveTitle(CustomDiscs plugin, ItemStack stack, ItemMeta meta, String fallback) {
        NamespacedKey customDiscKey = customDiscKey(plugin);
        boolean customDisc = meta != null && meta.getPersistentDataContainer().has(customDiscKey);
        if (customDisc) {
            String fileName = meta.getPersistentDataContainer().get(customDiscKey, PersistentDataType.STRING);
            return resolveMetaTitle(meta, fileName == null || fileName.isBlank() ? fallback : fileName);
        }
        String metaTitle = resolveMetaTitle(meta, null);
        if (metaTitle != null) {
            return metaTitle;
        }
        JukeboxSong song = jukeboxSong(stack);
        if (song != null) {
            String description = componentText(song.getDescription());
            if (!description.isEmpty()) {
                return description;
            }
            if (song.getKey() != null && !song.getKey().getKey().isBlank()) {
                return song.getKey().getKey();
            }
        }
        return fallback;
    }

    private static String resolveMetaTitle(ItemMeta meta, String fallback) {
        if (meta != null) {
            List<Component> lore = meta.lore();
            if (lore != null && !lore.isEmpty()) {
                String fromLore = componentText(lore.getFirst());
                if (!fromLore.isEmpty()) {
                    return fromLore;
                }
            }
            if (meta.hasDisplayName() && meta.displayName() != null) {
                String fromName = componentText(meta.displayName());
                if (!fromName.isEmpty()) {
                    return fromName;
                }
            }
        }
        return fallback;
    }

    private static String componentText(Component component) {
        if (component == null) {
            return "";
        }
        Component rendered = GlobalTranslator.render(component, Locale.US);
        String text = PlainTextComponentSerializer.plainText().serialize(rendered).trim();
        if (text.isEmpty()) {
            return "";
        }
        if (rendered instanceof TranslatableComponent translatable && text.equals(translatable.key())) {
            String fallback = translatable.fallback();
            if (fallback != null && !fallback.isBlank() && !fallback.equals(translatable.key())) {
                return fallback.trim();
            }
            return "";
        }
        return text;
    }

    private static JukeboxSong jukeboxSong(ItemStack stack) {
        if (!stack.hasData(DataComponentTypes.JUKEBOX_PLAYABLE)) {
            return null;
        }
        JukeboxPlayable playable = stack.getData(DataComponentTypes.JUKEBOX_PLAYABLE);
        return playable == null ? null : playable.jukeboxSong();
    }

    private static NamespacedKey customDiscKey(CustomDiscs plugin) {
        if (plugin != null) {
            return new NamespacedKey(plugin, CUSTOM_DISC_KEY);
        }
        return new NamespacedKey("customdiscs", CUSTOM_DISC_KEY);
    }

    private static String getFileExtension(String filename) {
        int dotIndex = filename.lastIndexOf(".");
        if (dotIndex > 0) {
            return filename.substring(dotIndex + 1);
        }
        return "";
    }
}
