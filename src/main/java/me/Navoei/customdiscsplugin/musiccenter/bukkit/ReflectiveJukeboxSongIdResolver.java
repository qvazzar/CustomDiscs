package me.Navoei.customdiscsplugin.musiccenter.bukkit;

import org.bukkit.JukeboxSong;

import java.lang.reflect.Method;
import java.util.Objects;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.logging.Level;
import java.util.logging.Logger;

/**
 * Resolves the raw jukebox song registry id through the server registry.
 * <p>
 * Bukkit exposes a keyed registry of jukebox songs but no numeric id, while the vanilla level event needs the raw
 * registry id. The reflective access is isolated in this adapter so the rest of the plugin compiles against the public
 * API and a missing internal class only disables vanilla discs with a single clear log entry.
 */
public final class ReflectiveJukeboxSongIdResolver implements JukeboxSongIdResolver {

    private static final String CRAFT_REGISTRY_CLASS = "org.bukkit.craftbukkit.CraftRegistry";
    private static final String REGISTRIES_CLASS = "net.minecraft.core.registries.Registries";
    private static final String RESOURCE_KEY_CLASS = "net.minecraft.resources.ResourceKey";
    private static final String MINECRAFT_REGISTRY_CLASS = "net.minecraft.core.Registry";
    private static final String JUKEBOX_SONG_KEY_FIELD = "JUKEBOX_SONG";

    private final Logger logger;
    private final AtomicBoolean failureLogged = new AtomicBoolean(false);
    private volatile Method getIdMethod;
    private volatile Method getMinecraftRegistryMethod;
    private volatile Object jukeboxSongResourceKey;
    private volatile Object jukeboxSongRegistry;

    public ReflectiveJukeboxSongIdResolver(Logger logger) {
        this.logger = Objects.requireNonNull(logger, "logger");
    }

    @Override
    public int resolveId(JukeboxSong song) {
        if (song == null) {
            return -1;
        }
        try {
            Object handle = song.getClass().getMethod("getHandle").invoke(song);
            Object registry = jukeboxSongRegistry();
            Method getId = getIdMethod;
            if (getId == null) {
                getId = Class.forName(MINECRAFT_REGISTRY_CLASS).getMethod("getId", Object.class);
                getIdMethod = getId;
            }
            Object result = getId.invoke(registry, handle);
            return result instanceof Integer id ? id : -1;
        } catch (ReflectiveOperationException | RuntimeException e) {
            if (failureLogged.compareAndSet(false, true)) {
                logger.log(Level.WARNING, "Failed to resolve jukebox song registry id; vanilla discs in music centers are unavailable", e);
            }
            return -1;
        }
    }

    private Object jukeboxSongRegistry() throws ReflectiveOperationException {
        Object cached = jukeboxSongRegistry;
        if (cached != null) {
            return cached;
        }
        synchronized (this) {
            if (jukeboxSongRegistry != null) {
                return jukeboxSongRegistry;
            }
            Object resourceKey = jukeboxSongResourceKey;
            if (resourceKey == null) {
                Class<?> registries = Class.forName(REGISTRIES_CLASS);
                resourceKey = registries.getField(JUKEBOX_SONG_KEY_FIELD).get(null);
                jukeboxSongResourceKey = resourceKey;
            }
            Method getRegistry = getMinecraftRegistryMethod;
            if (getRegistry == null) {
                Class<?> craftRegistry = Class.forName(CRAFT_REGISTRY_CLASS);
                Class<?> resourceKeyClass = Class.forName(RESOURCE_KEY_CLASS);
                getRegistry = craftRegistry.getMethod("getMinecraftRegistry", resourceKeyClass);
                getMinecraftRegistryMethod = getRegistry;
            }
            Object registry = getRegistry.invoke(null, resourceKey);
            if (registry == null) {
                throw new IllegalStateException("Minecraft jukebox song registry is not available");
            }
            jukeboxSongRegistry = registry;
            return registry;
        }
    }
}
