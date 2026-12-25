package me.Navoei.customdiscsplugin.musiccenter.bukkit;

import me.Navoei.customdiscsplugin.musiccenter.CenterPlaybackEvent;
import me.Navoei.customdiscsplugin.musiccenter.CenterPlaybackOutput;
import me.Navoei.customdiscsplugin.musiccenter.CenterTrack;

import io.papermc.paper.threadedregions.scheduler.ScheduledTask;

import org.bukkit.Effect;
import org.bukkit.Location;
import org.bukkit.World;
import org.bukkit.entity.Player;

import javax.annotation.Nullable;
import java.util.List;
import java.util.Objects;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Function;
import java.util.logging.Level;
import java.util.logging.Logger;

/**
 * Vanilla jukebox song playback of one center session. Uses positional jukebox level events for start and stop and
 * owns only its own timer and recipient list.
 */
final class VanillaJukeboxPlayback implements CenterPlaybackOutput.StartedPlayback {

    @FunctionalInterface
    interface TimerScheduler {
        @Nullable
        ScheduledTask schedule(Location location, long delayTicks, Runnable action);
    }

    private final World world;
    private final Location soundLocation;
    private final List<UUID> recipients;
    private final Function<UUID, Player> playerLookup;
    private final long generation;
    private final CenterPlaybackOutput.Events events;
    private final UUID centerId;
    private final Logger logger;
    private final AtomicBoolean stopped = new AtomicBoolean(false);
    private final AtomicReference<ScheduledTask> task = new AtomicReference<>();

    private VanillaJukeboxPlayback(World world, Location soundLocation, List<UUID> recipients,
                                   Function<UUID, Player> playerLookup, long generation,
                                   CenterPlaybackOutput.Events events, UUID centerId, Logger logger) {
        this.world = Objects.requireNonNull(world, "world");
        this.soundLocation = Objects.requireNonNull(soundLocation, "soundLocation");
        this.recipients = List.copyOf(recipients);
        this.playerLookup = Objects.requireNonNull(playerLookup, "playerLookup");
        this.generation = generation;
        this.events = Objects.requireNonNull(events, "events");
        this.centerId = Objects.requireNonNull(centerId, "centerId");
        this.logger = Objects.requireNonNull(logger, "logger");
    }

    @Nullable
    static VanillaJukeboxPlayback start(CenterTrack.VanillaTrack track, long generation, World world,
                                        Location soundLocation, List<UUID> recipients,
                                        Function<UUID, Player> playerLookup, TimerScheduler timerScheduler,
                                        CenterPlaybackOutput.Events events, UUID centerId, Logger logger) {
        VanillaJukeboxPlayback playback = new VanillaJukeboxPlayback(
                world, soundLocation, recipients, playerLookup, generation, events, centerId, logger);
        ScheduledTask scheduledTask;
        try {
            scheduledTask = timerScheduler.schedule(soundLocation, track.durationTicks(), playback::complete);
        } catch (RuntimeException e) {
            logger.log(Level.WARNING, "Music center " + centerId + " could not schedule vanilla song completion", e);
            return null;
        }
        if (scheduledTask == null) {
            logger.warning("Music center " + centerId + " could not schedule vanilla song completion");
            return null;
        }
        playback.task.set(scheduledTask);
        try {
            for (UUID recipientId : recipients) {
                Player player = playerLookup.apply(recipientId);
                if (player != null && player.isOnline()) {
                    player.playEffect(soundLocation, Effect.RECORD_PLAY, track.songRegistryId());
                }
            }
        } catch (RuntimeException e) {
            logger.log(Level.WARNING, "Music center " + centerId + " failed to start vanilla song playback", e);
            playback.stop();
            return null;
        }
        return playback;
    }

    private void complete() {
        if (!stopped.compareAndSet(false, true)) {
            return;
        }
        cancelTask();
        sendStopEffects();
        try {
            events.onFinished(generation, CenterPlaybackEvent.COMPLETED, null);
        } catch (RuntimeException e) {
            logger.log(Level.WARNING, "Music center " + centerId + " vanilla completion callback failed", e);
        }
    }

    @Override
    public void stop() {
        if (!stopped.compareAndSet(false, true)) {
            return;
        }
        cancelTask();
        sendStopEffects();
    }

    private void cancelTask() {
        ScheduledTask scheduledTask = task.get();
        if (scheduledTask != null) {
            try {
                scheduledTask.cancel();
            } catch (RuntimeException e) {
                logger.log(Level.FINE, "Music center " + centerId + " vanilla timer was already finished", e);
            }
        }
    }

    private void sendStopEffects() {
        for (UUID recipientId : recipients) {
            Player player = playerLookup.apply(recipientId);
            if (player == null || !player.isOnline() || !world.equals(player.getWorld())) {
                continue;
            }
            try {
                player.playEffect(soundLocation, Effect.SOUND_STOP_JUKEBOX_SONG, 0);
            } catch (RuntimeException e) {
                logger.log(Level.WARNING, "Music center " + centerId
                        + " failed to stop vanilla song for player " + recipientId, e);
            }
        }
    }
}
