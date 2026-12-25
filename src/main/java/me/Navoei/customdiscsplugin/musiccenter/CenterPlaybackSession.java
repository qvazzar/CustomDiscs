package me.Navoei.customdiscsplugin.musiccenter;

import javax.annotation.Nullable;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Random;
import java.util.Set;
import java.util.UUID;
import java.util.function.Consumer;
import java.util.logging.Level;
import java.util.logging.Logger;

/**
 * Playback state of a single music center. Owns the queue, the launch generation and one active output.
 * <p>
 * All control methods must run on the game thread. Output callbacks may arrive from any thread: they check the launch
 * generation first and schedule the transition back to the game thread, so a late callback of a stopped or replaced
 * playback never touches the new one.
 */
public final class CenterPlaybackSession {

    private final UUID centerId;
    private final CenterPosition position;
    private final CenterPlaybackOutput output;
    private final CenterTrackResolver resolver;
    private final CenterPlaybackScheduler scheduler;
    private final CenterPlaybackNotifier notifier;
    private final Consumer<CenterPlaybackSettings> settingsListener;
    private final Logger logger;
    private volatile Consumer<UUID> stateListener = centerId -> {
    };
    private final MusicCenterQueue queue;
    private final Map<UUID, DiscRecord> discsById = new HashMap<>();

    private volatile long generation;
    private volatile boolean disposed;
    private boolean playing;
    private boolean currentVanilla;
    @Nullable
    private String currentTitle;
    @Nullable
    private CenterPlaybackOutput.StartedPlayback activePlayback;
    @Nullable
    private CenterPlaybackSettings lastNotifiedSettings;

    public CenterPlaybackSession(UUID centerId,
                                 CenterPosition position,
                                 List<DiscRecord> discs,
                                 boolean shuffle,
                                 RepeatMode repeatMode,
                                 @Nullable UUID selectedDiscId,
                                 CenterPlaybackOutput output,
                                 CenterTrackResolver resolver,
                                 CenterPlaybackScheduler scheduler,
                                 CenterPlaybackNotifier notifier,
                                 Consumer<CenterPlaybackSettings> settingsListener,
                                 Logger logger) {
        this(centerId, position, discs, shuffle, repeatMode, selectedDiscId, output, resolver, scheduler,
                notifier, settingsListener, logger, new Random());
    }

    CenterPlaybackSession(UUID centerId,
                          CenterPosition position,
                          List<DiscRecord> discs,
                          boolean shuffle,
                          RepeatMode repeatMode,
                          @Nullable UUID selectedDiscId,
                          CenterPlaybackOutput output,
                          CenterTrackResolver resolver,
                          CenterPlaybackScheduler scheduler,
                          CenterPlaybackNotifier notifier,
                          Consumer<CenterPlaybackSettings> settingsListener,
                          Logger logger,
                          Random random) {
        this.centerId = Objects.requireNonNull(centerId, "centerId");
        this.position = Objects.requireNonNull(position, "position");
        Objects.requireNonNull(discs, "discs");
        this.output = Objects.requireNonNull(output, "output");
        this.resolver = Objects.requireNonNull(resolver, "resolver");
        this.scheduler = Objects.requireNonNull(scheduler, "scheduler");
        this.notifier = Objects.requireNonNull(notifier, "notifier");
        this.settingsListener = Objects.requireNonNull(settingsListener, "settingsListener");
        this.logger = Objects.requireNonNull(logger, "logger");
        this.queue = new MusicCenterQueue(discs, repeatMode, shuffle, random);
        indexDiscs(discs);
        if (selectedDiscId != null && queue.orderedIds().contains(selectedDiscId)) {
            queue.select(selectedDiscId);
        }
        this.lastNotifiedSettings = currentSettings();
    }

    public UUID centerId() {
        return centerId;
    }

    /**
     * Registers a listener notified on every playback or library state change of this session.
     */
    public void setStateListener(Consumer<UUID> stateListener) {
        this.stateListener = Objects.requireNonNull(stateListener, "stateListener");
    }

    public CenterPosition position() {
        return position;
    }

    public boolean isPlaying() {
        return playing;
    }

    public boolean isDisposed() {
        return disposed;
    }

    /**
     * Starts playback from the beginning of the queue or a new shuffle cycle.
     *
     * @return true when playback actually started
     */
    public boolean start() {
        if (disposed || queue.isEmpty()) {
            return false;
        }
        invalidatePlayback();
        Optional<UUID> target = queue.current().isPresent()
                ? queue.select(queue.current().get())
                : queue.start();
        if (target.isEmpty()) {
            finishIdle();
            return false;
        }
        startQueueCurrentWithFallback();
        notifyStateChanged();
        return playing;
    }

    /**
     * Stops playback without an automatic transition. The current queue selection is kept.
     *
     * @return true when there was an active playback to stop
     */
    public boolean stop() {
        if (disposed) {
            return false;
        }
        boolean hadPlayback = playing || activePlayback != null;
        if (hadPlayback) {
            invalidatePlayback();
            notifyStateChanged();
        }
        return hadPlayback;
    }

    /**
     * Moves to the next queue entry. At the end of a non-repeating queue playback stops.
     *
     * @return true when playback of the next entry started
     */
    public boolean next() {
        if (disposed) {
            return false;
        }
        Optional<UUID> target = queue.current().isPresent() ? queue.skipToNext() : queue.start();
        invalidatePlayback();
        if (target.isEmpty()) {
            finishIdle();
            return false;
        }
        startQueueCurrentWithFallback();
        notifyStateChanged();
        return playing;
    }

    /**
     * Goes back in the queue history, skipping removed records.
     *
     * @return true when playback of the previous entry started
     */
    public boolean previous() {
        if (disposed) {
            return false;
        }
        Optional<UUID> target = queue.previous();
        if (target.isEmpty()) {
            return false;
        }
        invalidatePlayback();
        startQueueCurrentWithFallback();
        notifyStateChanged();
        return playing;
    }

    /**
     * Selects a disc directly and starts it from the beginning.
     *
     * @return the selected disc id, or empty when it is not in the queue
     */
    public Optional<UUID> selectDisc(UUID discId) {
        Objects.requireNonNull(discId, "discId");
        if (disposed) {
            return Optional.empty();
        }
        Optional<UUID> target = queue.select(discId);
        if (target.isEmpty()) {
            return Optional.empty();
        }
        invalidatePlayback();
        startQueueCurrentWithFallback();
        notifyStateChanged();
        return target;
    }

    public void setShuffle(boolean shuffle) {
        if (disposed) {
            return;
        }
        queue.setShuffle(shuffle);
        notifySettingsIfChanged();
        notifyStateChanged();
    }

    public void setRepeatMode(RepeatMode repeatMode) {
        Objects.requireNonNull(repeatMode, "repeatMode");
        if (disposed) {
            return;
        }
        queue.setRepeatMode(repeatMode);
        notifySettingsIfChanged();
        notifyStateChanged();
    }

    /**
     * Applies a library snapshot. A removed current disc stops its playback and continues with the next current entry;
     * a reorder of a playing disc keeps the audio running.
     */
    public void refreshLibrary(List<DiscRecord> newDiscs) {
        if (disposed) {
            return;
        }
        Objects.requireNonNull(newDiscs, "newDiscs");
        List<DiscRecord> copy = List.copyOf(newDiscs);
        Map<UUID, DiscRecord> newById = new HashMap<>();
        for (DiscRecord disc : copy) {
            newById.put(disc.id(), disc);
        }
        Set<UUID> oldIds = new HashSet<>(queue.orderedIds());
        UUID currentBefore = queue.current().orElse(null);
        boolean currentRemoved = false;
        boolean wasPlaying = playing;
        for (UUID oldId : queue.orderedIds()) {
            if (!newById.containsKey(oldId)) {
                if (oldId.equals(currentBefore)) {
                    currentRemoved = true;
                }
                queue.removeDisc(oldId);
            }
        }
        queue.rebindSlots(copy);
        for (DiscRecord disc : copy) {
            if (!oldIds.contains(disc.id())) {
                queue.addDisc(disc);
            }
        }
        discsById.clear();
        discsById.putAll(newById);
        try {
            if (!queue.orderedIds().equals(slotOrderedIds(copy))) {
                queue.reorder(copy);
            }
        } catch (IllegalArgumentException e) {
            logger.log(Level.WARNING, "Failed to apply music center " + centerId + " queue order", e);
        }
        if (currentRemoved) {
            invalidatePlayback();
            notifySettingsIfChanged();
            if (wasPlaying && queue.current().isPresent()) {
                startQueueCurrentWithFallback();
            }
        }
        notifyStateChanged();
    }

    /**
     * Stops playback and releases the active output. No automatic transition is made on unload or disable.
     */
    public void dispose() {
        if (disposed) {
            return;
        }
        invalidatePlayback();
        disposed = true;
        try {
            output.close();
        } catch (RuntimeException e) {
            logger.log(Level.WARNING, "Music center " + centerId + " output close failed", e);
        }
        notifyStateChanged();
    }

    public CenterPlaybackStatus status() {
        return new CenterPlaybackStatus(centerId, playing, queue.current().orElse(null),
                playing ? currentTitle : null, playing && currentVanilla,
                queue.isShuffle(), queue.repeatMode(), generation, queue.orderedIds());
    }

    private void startQueueCurrentWithFallback() {
        while (!disposed) {
            Optional<UUID> current = queue.current();
            if (current.isEmpty()) {
                finishIdle();
                return;
            }
            UUID discId = current.get();
            DiscRecord disc = discsById.get(discId);
            if (disc == null) {
                queue.trackFailed();
                continue;
            }
            TrackResolution resolution;
            try {
                resolution = resolver.resolve(disc);
            } catch (RuntimeException e) {
                resolution = new TrackResolution.Unavailable(CenterTrackProblem.CUSTOM_FILE_UNAVAILABLE,
                        "Unknown", e.getMessage());
            }
            if (resolution instanceof TrackResolution.Unavailable unavailable) {
                reportUnavailable(discId, unavailable.title(), unavailable.problem(), unavailable.detail());
                if (!advanceAfterFailure()) {
                    return;
                }
                continue;
            }
            CenterTrack track = ((TrackResolution.Playable) resolution).track();
            long startGeneration = ++generation;
            CenterPlaybackOutput.StartedPlayback started;
            try {
                started = output.start(track, startGeneration, (eventGeneration, event, detail) ->
                        handleOutputEvent(eventGeneration, event, detail));
            } catch (RuntimeException e) {
                logger.log(Level.WARNING, "Music center " + centerId + " output failed for disc " + discId, e);
                started = null;
            }
            if (started == null) {
                CenterTrackProblem problem = track instanceof CenterTrack.VanillaTrack
                        ? CenterTrackProblem.VANILLA_UNAVAILABLE
                        : CenterTrackProblem.CUSTOM_FILE_UNAVAILABLE;
                reportUnavailable(discId, track.title(), problem, "Playback output unavailable");
                if (!advanceAfterFailure()) {
                    return;
                }
                continue;
            }
            activePlayback = started;
            playing = true;
            currentTitle = track.title();
            currentVanilla = track instanceof CenterTrack.VanillaTrack;
            notifySettingsIfChanged();
            return;
        }
    }

    private boolean advanceAfterFailure() {
        Optional<UUID> next = queue.trackFailed();
        if (next.isEmpty()) {
            activePlayback = null;
            playing = false;
            currentTitle = null;
            currentVanilla = false;
            notifySettingsIfChanged();
            return false;
        }
        return true;
    }

    private void reportUnavailable(UUID discId, String title, CenterTrackProblem problem, String detail) {
        logger.warning("Music center " + centerId + " cannot play disc " + discId + " (" + title + "): "
                + problem + (detail == null || detail.isBlank() ? "" : ": " + detail));
        try {
            notifier.trackUnavailable(position, title, problem, detail);
        } catch (RuntimeException e) {
            logger.log(Level.WARNING, "Music center " + centerId + " notification failed", e);
        }
    }

    private void handleOutputEvent(long eventGeneration, CenterPlaybackEvent event, @Nullable String detail) {
        if (disposed || eventGeneration != generation) {
            return;
        }
        scheduler.runOnGameThread(() -> processOutputEvent(eventGeneration, event, detail));
    }

    private void processOutputEvent(long eventGeneration, CenterPlaybackEvent event, @Nullable String detail) {
        if (disposed || eventGeneration != generation) {
            return;
        }
        String finishedTitle = currentTitle == null ? "Unknown" : currentTitle;
        boolean finishedVanilla = currentVanilla;
        activePlayback = null;
        playing = false;
        currentTitle = null;
        currentVanilla = false;
        switch (event) {
            case STOPPED -> notifySettingsIfChanged();
            case COMPLETED -> {
                Optional<UUID> next = queue.finishCurrent();
                if (next.isEmpty()) {
                    notifySettingsIfChanged();
                } else {
                    startQueueCurrentWithFallback();
                }
            }
            case ERROR -> {
                CenterTrackProblem problem = finishedVanilla
                        ? CenterTrackProblem.VANILLA_UNAVAILABLE
                        : CenterTrackProblem.CUSTOM_FILE_UNAVAILABLE;
                reportUnavailable(queue.current().orElse(null), finishedTitle, problem,
                        detail == null || detail.isBlank() ? "Playback error" : detail);
                if (advanceAfterFailure()) {
                    startQueueCurrentWithFallback();
                }
            }
        }
        notifyStateChanged();
    }

    private void invalidatePlayback() {
        generation++;
        CenterPlaybackOutput.StartedPlayback handle = activePlayback;
        activePlayback = null;
        playing = false;
        currentTitle = null;
        currentVanilla = false;
        if (handle != null) {
            try {
                handle.stop();
            } catch (RuntimeException e) {
                logger.log(Level.WARNING, "Music center " + centerId + " failed to stop playback", e);
            }
        }
    }

    private void finishIdle() {
        invalidatePlayback();
        notifySettingsIfChanged();
        notifyStateChanged();
    }

    private CenterPlaybackSettings currentSettings() {
        return new CenterPlaybackSettings(centerId, queue.isShuffle(), queue.repeatMode(),
                queue.current().orElse(null));
    }

    private void notifySettingsIfChanged() {
        if (disposed) {
            return;
        }
        CenterPlaybackSettings settings = currentSettings();
        if (settings.equals(lastNotifiedSettings)) {
            return;
        }
        lastNotifiedSettings = settings;
        try {
            settingsListener.accept(settings);
        } catch (RuntimeException e) {
            logger.log(Level.WARNING, "Music center " + centerId + " settings listener failed", e);
        }
    }

    private void notifyStateChanged() {
        try {
            stateListener.accept(centerId);
        } catch (RuntimeException e) {
            logger.log(Level.WARNING, "Music center " + centerId + " state listener failed", e);
        }
    }

    private void indexDiscs(List<DiscRecord> discs) {
        discsById.clear();
        for (DiscRecord disc : discs) {
            discsById.put(disc.id(), disc);
        }
    }

    private static List<UUID> slotOrderedIds(List<DiscRecord> discs) {
        return discs.stream()
                .sorted((left, right) -> Integer.compare(left.slot(), right.slot()))
                .map(DiscRecord::id)
                .toList();
    }
}
