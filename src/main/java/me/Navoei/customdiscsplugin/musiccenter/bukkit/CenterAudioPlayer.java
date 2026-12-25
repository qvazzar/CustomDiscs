package me.Navoei.customdiscsplugin.musiccenter.bukkit;

import me.Navoei.customdiscsplugin.CustomDiscs;
import me.Navoei.customdiscsplugin.PlayerManager;
import me.Navoei.customdiscsplugin.VoicePlugin;
import me.Navoei.customdiscsplugin.language.Lang;
import me.Navoei.customdiscsplugin.musiccenter.MusicdataFileGuard;
import me.Navoei.customdiscsplugin.utils.MusicEncoderFactory;

import de.maxhenkel.voicechat.api.ServerPlayer;
import de.maxhenkel.voicechat.api.VoicechatServerApi;
import de.maxhenkel.voicechat.api.audiochannel.AudioPlayer;
import de.maxhenkel.voicechat.api.audiochannel.LocationalAudioChannel;

import net.kyori.adventure.text.serializer.legacy.LegacyComponentSerializer;

import org.bukkit.Location;
import org.bukkit.entity.Player;

import javax.annotation.Nullable;
import javax.sound.sampled.AudioFormat;
import javax.sound.sampled.AudioInputStream;
import java.io.IOException;
import java.nio.file.Path;
import java.util.Collection;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import java.util.logging.Level;
import java.util.logging.Logger;

/**
 * Plays CustomDiscs files of a music center on separate locational voice chat channels without touching the ordinary
 * jukebox, horn and head playback paths in {@link PlayerManager}.
 * <p>
 * Decoding and encoding reuse {@link PlayerManager#getAudioInputStream(Path, AudioFormat)} and
 * {@link MusicEncoderFactory}. File reads happen on the dedicated audio thread; the real path is validated inside
 * musicdata before the stream is opened.
 */
public final class CenterAudioPlayer {

    public enum Result {
        COMPLETED,
        STOPPED,
        ERROR
    }

    public interface Callback {
        void onFinished(Result result, @Nullable Throwable error);
    }

    public interface Handle {
        UUID id();

        void stop();
    }

    private static final AudioFormat FORMAT = new AudioFormat(AudioFormat.Encoding.PCM_SIGNED,
            48000F, 16, 1, 2, 48000F, false, Map.of("interpolation", "sinc"));
    private static final int FRAME_SIZE_BYTES = 1920;

    private final CustomDiscs plugin;
    private final Logger logger;
    private final ExecutorService openExecutor;
    private final ConcurrentHashMap<UUID, Set<PlaybackJob>> activeJobs = new ConcurrentHashMap<>();

    public CenterAudioPlayer(CustomDiscs plugin, Logger logger) {
        this.plugin = Objects.requireNonNull(plugin, "plugin");
        this.logger = Objects.requireNonNull(logger, "logger");
        this.openExecutor = Executors.newSingleThreadExecutor(runnable -> {
            Thread thread = new Thread(runnable, "MusicCenterAudioOpenThread");
            thread.setDaemon(true);
            return thread;
        });
    }

    /**
     * Starts a custom track for a center. Must be called on the game thread.
     *
     * @return a handle for this exact playback, or null when the voice chat channel is unavailable
     */
    @Nullable
    public Handle play(VoicechatServerApi api, Path musicDataRoot, Path soundFilePath, UUID centerId,
                       Location centerLocation, float range, @Nullable String songName, boolean showNowPlaying,
                       Callback callback) {
        Objects.requireNonNull(api, "api");
        Objects.requireNonNull(musicDataRoot, "musicDataRoot");
        Objects.requireNonNull(soundFilePath, "soundFilePath");
        Objects.requireNonNull(centerId, "centerId");
        Objects.requireNonNull(centerLocation, "centerLocation");
        Objects.requireNonNull(callback, "callback");
        Location soundLocation = new Location(centerLocation.getWorld(),
                centerLocation.getX() + 0.5d,
                centerLocation.getY() + 0.5d,
                centerLocation.getZ() + 0.5d);
        LocationalAudioChannel audioChannel = api.createLocationalAudioChannel(centerId,
                api.fromServerLevel(centerLocation.getWorld()),
                api.createPosition(soundLocation.getX(), soundLocation.getY(), soundLocation.getZ()));
        if (audioChannel == null) {
            return null;
        }
        audioChannel.setCategory(VoicePlugin.MUSIC_DISC_CATEGORY);
        audioChannel.setDistance(range);
        Collection<ServerPlayer> playersInRange = api.getPlayersInRange(
                api.fromServerLevel(centerLocation.getWorld()), audioChannel.getLocation(), range);
        if (showNowPlaying) {
            sendNowPlaying(playersInRange, songName);
        }
        PlaybackJob job = new PlaybackJob(api, audioChannel, musicDataRoot, soundFilePath, centerId, callback);
        activeJobs.computeIfAbsent(centerId, key -> ConcurrentHashMap.newKeySet()).add(job);
        try {
            openExecutor.execute(job::run);
        } catch (RejectedExecutionException e) {
            removeActive(job);
            return null;
        }
        return job;
    }

    /**
     * Checks whether a custom playback with the given center id is still active.
     */
    public boolean isActive(UUID centerId) {
        if (centerId == null) {
            return false;
        }
        Set<PlaybackJob> jobs = activeJobs.get(centerId);
        return jobs != null && !jobs.isEmpty();
    }

    /**
     * Stops active jobs and releases the audio open thread during center unload or plugin disable.
     */
    public void close() {
        for (Set<PlaybackJob> jobs : activeJobs.values()) {
            for (PlaybackJob job : jobs) {
                job.stop();
            }
        }
        activeJobs.clear();
        openExecutor.shutdownNow();
    }

    private void removeActive(PlaybackJob job) {
        Set<PlaybackJob> jobs = activeJobs.get(job.id());
        if (jobs == null) {
            return;
        }
        jobs.remove(job);
        if (jobs.isEmpty()) {
            activeJobs.remove(job.id(), jobs);
        }
    }

    private void sendNowPlaying(Collection<ServerPlayer> playersInRange, @Nullable String songName) {
        String displayName = (songName == null || songName.isBlank()) ? "Unknown" : songName;
        for (ServerPlayer serverPlayer : playersInRange) {
            Player bukkitPlayer = (Player) serverPlayer.getPlayer();
            bukkitPlayer.sendActionBar(LegacyComponentSerializer.legacyAmpersand().deserialize(
                    Lang.NOW_PLAYING.forPlayer(bukkitPlayer).replace("%song_name%", displayName)));
        }
    }

    private short[] readSoundFile(VoicechatServerApi api, AudioInputStream inputStream) throws IOException {
        byte[] audioPacket = getAudioPacket(inputStream);
        if (audioPacket == null) {
            return null;
        }
        return api.getAudioConverter().bytesToShorts(audioPacket);
    }

    private byte[] getAudioPacket(AudioInputStream inputStream) throws IOException {
        byte[] buffer = new byte[FRAME_SIZE_BYTES];
        int bytesRead = inputStream.readNBytes(buffer, 0, FRAME_SIZE_BYTES);
        if (bytesRead <= 0) {
            return null;
        }
        for (int i = bytesRead; i < FRAME_SIZE_BYTES; i++) {
            buffer[i] = 0;
        }
        return adjustVolume(buffer, plugin.musicDiscVolume);
    }

    private byte[] adjustVolume(byte[] audioSamples, double volume) {
        if (audioSamples == null) {
            return null;
        }
        if (volume > 1d || volume < 0d) {
            logger.info("Error: The volume must be between 0 and 1 in the config!");
            return null;
        }
        byte[] array = new byte[audioSamples.length];
        for (int i = 0; i < array.length; i += 2) {
            short buf1 = audioSamples[i + 1];
            short buf2 = audioSamples[i];
            buf1 = (short) ((buf1 & 0xff) << 8);
            buf2 = (short) (buf2 & 0xff);
            short res = (short) (buf1 | buf2);
            res = (short) (res * volume);
            array[i] = (byte) res;
            array[i + 1] = (byte) (res >> 8);
        }
        return array;
    }

    private final class PlaybackJob implements Handle {
        private final VoicechatServerApi api;
        private final LocationalAudioChannel audioChannel;
        private final Path musicDataRoot;
        private final Path soundFilePath;
        private final UUID centerId;
        private final Callback callback;
        private final AtomicBoolean stopRequested = new AtomicBoolean(false);
        private final AtomicBoolean finished = new AtomicBoolean(false);
        private final AtomicReference<AudioPlayer> audioPlayer = new AtomicReference<>();

        private PlaybackJob(VoicechatServerApi api, LocationalAudioChannel audioChannel, Path musicDataRoot,
                            Path soundFilePath, UUID centerId, Callback callback) {
            this.api = api;
            this.audioChannel = audioChannel;
            this.musicDataRoot = musicDataRoot;
            this.soundFilePath = soundFilePath;
            this.centerId = centerId;
            this.callback = callback;
        }

        @Override
        public UUID id() {
            return centerId;
        }

        @Override
        public void stop() {
            stopRequested.set(true);
            AudioPlayer player = audioPlayer.get();
            if (player != null) {
                player.stopPlaying();
            }
        }

        private void run() {
            if (stopRequested.get()) {
                finish(Result.STOPPED, null);
                return;
            }
            AudioInputStream inputStream = null;
            try {
                Path realFile = MusicdataFileGuard.resolveContained(musicDataRoot, soundFilePath);
                if (stopRequested.get()) {
                    finish(Result.STOPPED, null);
                    return;
                }
                inputStream = PlayerManager.instance().getAudioInputStream(realFile, FORMAT);
                if (inputStream == null) {
                    throw new IOException("Unsupported audio file format: " + realFile.getFileName());
                }
                if (stopRequested.get()) {
                    closeQuietly(inputStream);
                    finish(Result.STOPPED, null);
                    return;
                }
                AudioInputStream activeStream = inputStream;
                AtomicReference<Throwable> readError = new AtomicReference<>();
                AudioPlayer player = api.createAudioPlayer(audioChannel,
                        MusicEncoderFactory.create(api, plugin.encoderBitrate, plugin.encoderComplexity,
                                plugin.encoderVbr, plugin.encoderFec),
                        () -> {
                            try {
                                return readSoundFile(api, activeStream);
                            } catch (Exception e) {
                                readError.compareAndSet(null, e);
                                logger.log(Level.WARNING, "Music center " + centerId
                                        + " failed while reading audio stream", e);
                                return null;
                            }
                        });
                if (player == null) {
                    closeQuietly(inputStream);
                    throw new IOException("Audio player could not be created");
                }
                player.setOnStopped(() -> {
                    closeQuietly(activeStream);
                    Throwable error = readError.get();
                    Result result;
                    if (stopRequested.get()) {
                        result = Result.STOPPED;
                    } else if (error != null) {
                        result = Result.ERROR;
                    } else {
                        result = Result.COMPLETED;
                    }
                    finish(result, error);
                });
                audioPlayer.set(player);
                player.startPlaying();
                if (stopRequested.get()) {
                    player.stopPlaying();
                }
            } catch (Exception e) {
                closeQuietly(inputStream);
                if (stopRequested.get()) {
                    finish(Result.STOPPED, null);
                } else {
                    if (CustomDiscs.isDebugMode()) {
                        logger.log(Level.WARNING, "Music center " + centerId
                                + " failed to start audio track " + soundFilePath.getFileName(), e);
                    } else {
                        logger.warning("Music center " + centerId + " failed to start audio track "
                                + soundFilePath.getFileName() + ": " + e.getMessage());
                    }
                    finish(Result.ERROR, e);
                }
            }
        }

        private void finish(Result result, @Nullable Throwable error) {
            if (!finished.compareAndSet(false, true)) {
                return;
            }
            removeActive(this);
            try {
                callback.onFinished(result, error);
            } catch (RuntimeException e) {
                logger.log(Level.WARNING, "Music center audio callback failed for center " + centerId, e);
            }
        }

        private void closeQuietly(@Nullable AudioInputStream stream) {
            if (stream == null) {
                return;
            }
            try {
                stream.close();
            } catch (IOException e) {
                logger.warning("Failed to close music center audio stream for center " + centerId
                        + ": " + e.getMessage());
            }
        }
    }
}
