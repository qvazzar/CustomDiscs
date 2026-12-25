package me.Navoei.customdiscsplugin.musiccenter.bukkit;

import me.Navoei.customdiscsplugin.CustomDiscs;
import me.Navoei.customdiscsplugin.language.Lang;
import me.Navoei.customdiscsplugin.musiccenter.CenterPlaybackNotifier;
import me.Navoei.customdiscsplugin.musiccenter.CenterPlaybackOutput;
import me.Navoei.customdiscsplugin.musiccenter.CenterPlaybackScheduler;
import me.Navoei.customdiscsplugin.musiccenter.CenterPlaybackSession;
import me.Navoei.customdiscsplugin.musiccenter.CenterPlaybackSettings;
import me.Navoei.customdiscsplugin.musiccenter.CenterPlaybackStatus;
import me.Navoei.customdiscsplugin.musiccenter.CenterPosition;
import me.Navoei.customdiscsplugin.musiccenter.CenterRecord;
import me.Navoei.customdiscsplugin.musiccenter.CenterSession;
import me.Navoei.customdiscsplugin.musiccenter.CenterStatus;
import me.Navoei.customdiscsplugin.musiccenter.CenterTrackProblem;
import me.Navoei.customdiscsplugin.musiccenter.ExchangeRejectedException;
import me.Navoei.customdiscsplugin.musiccenter.MusicCenterLibrary;
import me.Navoei.customdiscsplugin.musiccenter.MusicCenterRepository;
import me.Navoei.customdiscsplugin.musiccenter.RepeatMode;

import net.kyori.adventure.text.Component;
import net.kyori.adventure.text.serializer.legacy.LegacyComponentSerializer;

import org.bukkit.Location;
import org.bukkit.World;
import org.bukkit.entity.Player;

import javax.annotation.Nullable;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.logging.Level;
import java.util.logging.Logger;

/**
 * Coordination service between music center sessions, the library and future menus.
 * <p>
 * Session control and all Bukkit access happen on the game thread. Library change notifications may come from the
 * serialized database thread of the exchange service; they are scheduled back to the game thread of the center.
 */
public final class MusicCenterPlaybackManager {

    private final CustomDiscs plugin;
    private final MusicCenterManager manager;
    private final MusicCenterLibrary library;
    private final MusicCenterRepository repository;
    private final Logger logger;
    private final MusicCenterTrackResolver resolver;
    private final ConcurrentHashMap<UUID, SessionHolder> sessions = new ConcurrentHashMap<>();

    public MusicCenterPlaybackManager(CustomDiscs plugin, MusicCenterManager manager, MusicCenterLibrary library,
                                      MusicCenterRepository repository, Logger logger) {
        this.plugin = Objects.requireNonNull(plugin, "plugin");
        this.manager = Objects.requireNonNull(manager, "manager");
        this.library = Objects.requireNonNull(library, "library");
        this.repository = Objects.requireNonNull(repository, "repository");
        this.logger = Objects.requireNonNull(logger, "logger");
        this.resolver = new MusicCenterTrackResolver(plugin, new ReflectiveJukeboxSongIdResolver(logger));
    }

    /**
     * Creates or restores a session for a loaded center. Restored settings and selection are kept, but playback waits
     * for an explicit start from the beginning of the queue.
     *
     * @apiNote Call on the game thread after the center session is published in the library.
     */
    public void onCenterLoaded(CenterSession loaded) {
        if (loaded == null || loaded.center() == null) {
            return;
        }
        UUID centerId = loaded.center().id();
        if (!loaded.isReady() || loaded.center().status() != CenterStatus.ACTIVE) {
            unloadCenter(centerId);
            return;
        }
        SessionHolder existing = sessions.get(centerId);
        if (existing != null) {
            if (existing.position().equals(loaded.position())) {
                existing.session().refreshLibrary(loaded.discs());
                return;
            }
            unloadCenter(centerId);
        }
        SessionHolder created = createSession(loaded);
        if (created != null) {
            sessions.put(centerId, created);
        }
    }

    /**
     * Schedules a queue refresh after a library change reported by the exchange service.
     *
     * @apiNote May be called from any thread.
     */
    public void onLibraryChanged(UUID centerId) {
        if (centerId == null) {
            return;
        }
        SessionHolder holder = sessions.get(centerId);
        if (holder == null) {
            return;
        }
        if (!manager.scheduleOnGameThread(holder.location(),
                "sync music center library " + centerId, () -> syncFromLibrary(centerId))) {
            logger.warning("Failed to schedule music center library sync for center " + centerId);
        }
    }

    /**
     * Stops playback and removes the session of an unloaded or destroyed center.
     *
     * @apiNote Call on the game thread.
     */
    public void unloadCenter(UUID centerId) {
        if (centerId == null) {
            return;
        }
        SessionHolder holder = sessions.remove(centerId);
        if (holder != null) {
            holder.session().dispose();
        }
    }

    /**
     * Stops all sessions and releases channels and audio jobs during plugin disable.
     *
     * @apiNote Call on the game thread during shutdown.
     */
    public void shutdown() {
        List<SessionHolder> holders = new ArrayList<>(sessions.values());
        sessions.clear();
        for (SessionHolder holder : holders) {
            try {
                holder.session().dispose();
            } catch (RuntimeException e) {
                logger.log(Level.WARNING, "Failed to dispose music center playback session "
                        + holder.session().centerId(), e);
            }
        }
    }

    /**
     * Starts playback from the beginning of the center queue.
     *
     * @apiNote Call on the game thread.
     */
    public boolean startPlayback(UUID centerId) {
        CenterPlaybackSession session = sessionFor(centerId);
        return session != null && session.start();
    }

    /**
     * Stops playback without an automatic transition.
     *
     * @apiNote Call on the game thread.
     */
    public boolean stopPlayback(UUID centerId) {
        CenterPlaybackSession session = sessionFor(centerId);
        return session != null && session.stop();
    }

    /**
     * Moves to the next entry of the center queue.
     *
     * @apiNote Call on the game thread.
     */
    public boolean skipToNext(UUID centerId) {
        CenterPlaybackSession session = sessionFor(centerId);
        return session != null && session.next();
    }

    /**
     * Moves to the previous entry from the center playback history.
     *
     * @apiNote Call on the game thread.
     */
    public boolean goToPrevious(UUID centerId) {
        CenterPlaybackSession session = sessionFor(centerId);
        return session != null && session.previous();
    }

    /**
     * Selects a disc directly and starts it from the beginning.
     *
     * @apiNote Call on the game thread.
     */
    public Optional<UUID> selectDisc(UUID centerId, UUID discId) {
        CenterPlaybackSession session = sessionFor(centerId);
        if (session == null) {
            return Optional.empty();
        }
        return session.selectDisc(discId);
    }

    /**
     * Enables or disables shuffle playback without restarting the current track.
     *
     * @apiNote Call on the game thread.
     */
    public boolean setShuffle(UUID centerId, boolean shuffle) {
        CenterPlaybackSession session = sessionFor(centerId);
        if (session == null) {
            return false;
        }
        session.setShuffle(shuffle);
        return true;
    }

    /**
     * Changes the repeat mode of the center queue.
     *
     * @apiNote Call on the game thread.
     */
    public boolean setRepeatMode(UUID centerId, RepeatMode repeatMode) {
        Objects.requireNonNull(repeatMode, "repeatMode");
        CenterPlaybackSession session = sessionFor(centerId);
        if (session == null) {
            return false;
        }
        session.setRepeatMode(repeatMode);
        return true;
    }

    /**
     * Re-reads the library snapshot of a loaded center and applies it to the queue.
     *
     * @apiNote Call on the game thread.
     */
    public boolean refreshQueue(UUID centerId) {
        SessionHolder holder = sessions.get(centerId);
        if (holder == null) {
            CenterPlaybackSession created = sessionFor(centerId);
            if (created == null) {
                return false;
            }
        }
        syncFromLibrary(centerId);
        return sessions.containsKey(centerId);
    }

    /**
     * Returns the current session state, or empty when the center is not loaded.
     *
     * @apiNote Call on the game thread.
     */
    public Optional<CenterPlaybackStatus> status(UUID centerId) {
        CenterPlaybackSession session = sessionFor(centerId);
        return session == null ? Optional.empty() : Optional.of(session.status());
    }

    /**
     * Checks whether the built-in voice chat output of a center has an active custom audio job.
     *
     * @apiNote Call on the game thread.
     */
    public boolean isCustomAudioActive(UUID centerId) {
        SessionHolder holder = centerId == null ? null : sessions.get(centerId);
        return holder != null && holder.output().isCustomActive();
    }

    private void syncFromLibrary(UUID centerId) {
        SessionHolder holder = sessions.get(centerId);
        if (holder == null) {
            return;
        }
        CenterSession loaded = library.findById(centerId).orElse(null);
        if (loaded == null || !loaded.isReady() || loaded.center() == null
                || loaded.center().status() != CenterStatus.ACTIVE) {
            unloadCenter(centerId);
            return;
        }
        holder.session().refreshLibrary(loaded.discs());
    }

    @Nullable
    private CenterPlaybackSession sessionFor(UUID centerId) {
        if (centerId == null) {
            return null;
        }
        SessionHolder holder = sessions.get(centerId);
        if (holder != null) {
            return holder.session();
        }
        CenterSession loaded = library.findById(centerId).orElse(null);
        if (loaded == null || !loaded.isReady() || loaded.center() == null
                || loaded.center().status() != CenterStatus.ACTIVE) {
            return null;
        }
        SessionHolder created = createSession(loaded);
        if (created == null) {
            return null;
        }
        sessions.put(centerId, created);
        return created.session();
    }

    @Nullable
    private SessionHolder createSession(CenterSession loaded) {
        CenterRecord center = loaded.center();
        if (center == null) {
            return null;
        }
        CenterPosition position = loaded.position();
        World world = plugin.getServer().getWorld(position.worldId());
        if (world == null) {
            logger.warning("Cannot create music center playback session for center " + center.id()
                    + ": world is not loaded");
            return null;
        }
        Location centerLocation = new Location(world, position.x(), position.y(), position.z());
        MusicCenterAudioOutput output = new MusicCenterAudioOutput(plugin, center.id(), centerLocation, logger);
        CenterPlaybackScheduler scheduler = task -> {
            Location location = new Location(world, position.x(), position.y(), position.z());
            if (!manager.scheduleOnGameThread(location,
                    "music center playback " + center.id(), task)) {
                logger.warning("Failed to schedule music center playback task for center " + center.id());
            }
        };
        CenterPlaybackNotifier notifier = new BukkitCenterPlaybackNotifier(world, position);
        CenterPlaybackSession session = new CenterPlaybackSession(
                center.id(),
                position,
                loaded.discs(),
                center.shuffle(),
                center.repeatMode(),
                center.selectedDiscId(),
                output,
                resolver,
                scheduler,
                notifier,
                this::persistSettings,
                logger);
        session.setStateListener(this::onSessionStateChanged);
        return new SessionHolder(position, world, session, output);
    }

    private void onSessionStateChanged(UUID centerId) {
        manager.onCenterPlaybackStateChanged(centerId);
    }

    private void persistSettings(CenterPlaybackSettings settings) {
        manager.submitDatabaseTask("save music center settings " + settings.centerId(), () -> {
            CenterRecord center = repository.findCenterById(settings.centerId()).orElse(null);
            if (center == null || center.status() != CenterStatus.ACTIVE) {
                return null;
            }
            UUID selected = settings.selectedDiscId();
            try {
                repository.saveCenterSettings(center.id(), center.stateVersion(),
                        settings.shuffle(), settings.repeatMode(), selected);
            } catch (ExchangeRejectedException e) {
                if (selected == null) {
                    throw e;
                }
                repository.saveCenterSettings(center.id(), center.stateVersion(),
                        settings.shuffle(), settings.repeatMode(), null);
            }
            library.refresh(center.id());
            manager.onCenterPlaybackStateChanged(center.id());
            return null;
        }).whenComplete((ignored, error) -> {
            if (error != null) {
                logger.log(Level.WARNING, "Failed to save music center playback settings center="
                        + settings.centerId(), error);
            }
        });
    }

    private final class BukkitCenterPlaybackNotifier implements CenterPlaybackNotifier {
        private final World world;
        private final CenterPosition position;

        private BukkitCenterPlaybackNotifier(World world, CenterPosition position) {
            this.world = world;
            this.position = position;
        }

        @Override
        public void trackUnavailable(CenterPosition ignored, String title, CenterTrackProblem problem, String detail) {
            Location centerLocation = new Location(world,
                    position.x() + 0.5d, position.y() + 0.5d, position.z() + 0.5d);
            double radius = Math.max(1.0d, plugin.musicDiscDistance);
            Lang messageKey = switch (problem) {
                case CUSTOM_FILE_UNAVAILABLE -> Lang.MUSIC_CENTER_FILE_UNAVAILABLE;
                case UNSUPPORTED_DISC -> Lang.MUSIC_CENTER_UNSUPPORTED_DISC;
                case VANILLA_UNAVAILABLE -> Lang.MUSIC_CENTER_VANILLA_UNAVAILABLE;
            };
            String displayTitle = title == null || title.isBlank() ? "Unknown" : title;
            for (Player player : world.getPlayers()) {
                if (player.getLocation().distanceSquared(centerLocation) <= radius * radius) {
                    Component message = LegacyComponentSerializer.legacyAmpersand().deserialize(
                            Lang.PREFIX.forPlayer(player)
                                    + messageKey.forPlayer(player).replace("%song_name%", displayTitle));
                    player.sendMessage(message);
                }
            }
        }
    }

    private record SessionHolder(CenterPosition position, World world, CenterPlaybackSession session,
                                 MusicCenterAudioOutput output) {
        private Location location() {
            return new Location(world, position.x(), position.y(), position.z());
        }
    }
}
