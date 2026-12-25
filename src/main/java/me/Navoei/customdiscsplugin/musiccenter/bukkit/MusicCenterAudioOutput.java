package me.Navoei.customdiscsplugin.musiccenter.bukkit;

import me.Navoei.customdiscsplugin.CustomDiscs;
import me.Navoei.customdiscsplugin.VoicePlugin;
import me.Navoei.customdiscsplugin.musiccenter.CenterPlaybackEvent;
import me.Navoei.customdiscsplugin.musiccenter.CenterPlaybackOutput;
import me.Navoei.customdiscsplugin.musiccenter.CenterTrack;

import de.maxhenkel.voicechat.api.VoicechatServerApi;

import org.bukkit.Location;
import org.bukkit.World;
import org.bukkit.entity.Player;

import javax.annotation.Nullable;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.UUID;
import java.util.function.Function;
import java.util.logging.Logger;

/**
 * Built-in speaker output of a music center. CustomDiscs discs use Simple Voice Chat channels through a dedicated
 * player; vanilla discs use the standard client jukebox song effects at the same block position.
 */
final class MusicCenterAudioOutput implements CenterPlaybackOutput {

    private final CustomDiscs plugin;
    private final UUID centerId;
    private final Location centerLocation;
    private final Logger logger;
    private final CenterAudioPlayer audioPlayer;

    MusicCenterAudioOutput(CustomDiscs plugin, UUID centerId, Location centerLocation, Logger logger) {
        this.plugin = Objects.requireNonNull(plugin, "plugin");
        this.centerId = Objects.requireNonNull(centerId, "centerId");
        this.centerLocation = Objects.requireNonNull(centerLocation, "centerLocation");
        this.logger = Objects.requireNonNull(logger, "logger");
        this.audioPlayer = new CenterAudioPlayer(plugin, logger);
    }

    @Nullable
    @Override
    public StartedPlayback start(CenterTrack track, long generation, Events events) {
        Objects.requireNonNull(track, "track");
        Objects.requireNonNull(events, "events");
        if (track instanceof CenterTrack.CustomTrack customTrack) {
            return startCustom(customTrack, generation, events);
        }
        if (track instanceof CenterTrack.VanillaTrack vanillaTrack) {
            return startVanilla(vanillaTrack, generation, events);
        }
        return null;
    }

    boolean isCustomActive() {
        return audioPlayer.isActive(centerId);
    }

    @Override
    public void close() {
        audioPlayer.close();
    }

    @Nullable
    private StartedPlayback startCustom(CenterTrack.CustomTrack track, long generation, Events events) {
        VoicechatServerApi api = VoicePlugin.voicechatServerApi;
        if (api == null) {
            logger.warning("Music center " + centerId + " cannot play custom track: voice chat server API is unavailable");
            return null;
        }
        Path musicDataRoot = plugin.getDataFolder().toPath().resolve("musicdata");
        CenterAudioPlayer.Handle handle = audioPlayer.play(
                api,
                musicDataRoot,
                track.file(),
                centerId,
                centerLocation,
                track.range(),
                track.title(),
                CustomDiscs.isMusicDiscPlayingEnable(),
                (result, error) -> {
                    switch (result) {
                        case COMPLETED -> events.onFinished(generation, CenterPlaybackEvent.COMPLETED, null);
                        case STOPPED -> events.onFinished(generation, CenterPlaybackEvent.STOPPED, null);
                        case ERROR -> events.onFinished(generation, CenterPlaybackEvent.ERROR,
                                error == null ? "Playback error" : String.valueOf(error.getMessage()));
                    }
                });
        if (handle == null) {
            return null;
        }
        return handle::stop;
    }

    @Nullable
    private StartedPlayback startVanilla(CenterTrack.VanillaTrack track, long generation, Events events) {
        World world = centerLocation.getWorld();
        if (world == null) {
            return null;
        }
        Location soundLocation = new Location(world,
                centerLocation.getX() + 0.5d,
                centerLocation.getY() + 0.5d,
                centerLocation.getZ() + 0.5d);
        double radius = Math.max(1.0d, track.range());
        List<UUID> recipients = new ArrayList<>();
        for (Player player : world.getPlayers()) {
            if (player.getLocation().distanceSquared(soundLocation) <= radius * radius) {
                recipients.add(player.getUniqueId());
            }
        }
        Function<UUID, Player> playerLookup = id -> plugin.getServer().getPlayer(id);
        VanillaJukeboxPlayback.TimerScheduler timerScheduler = (location, delayTicks, action) ->
                plugin.getServer().getRegionScheduler().runDelayed(plugin, centerLocation,
                        scheduled -> action.run(), delayTicks);
        return VanillaJukeboxPlayback.start(track, generation, world, soundLocation, recipients,
                playerLookup, timerScheduler, events, centerId, logger);
    }
}
