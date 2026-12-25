package me.Navoei.customdiscsplugin.musiccenter;

import javax.annotation.Nullable;

/**
 * Audio output of a single music center session. Initially only the built-in speaker is implemented.
 */
@FunctionalInterface
public interface CenterPlaybackOutput {

    /**
     * Starts a track on this output. Called on the game thread.
     *
     * @return a handle that stops this playback, or null when the output is unavailable
     */
    @Nullable
    StartedPlayback start(CenterTrack track, long generation, Events events);

    interface Events {
        void onFinished(long generation, CenterPlaybackEvent event, @Nullable String errorDetail);
    }

    interface StartedPlayback {
        void stop();
    }

    /**
     * Releases resources owned by this output when its center session is disposed.
     */
    default void close() {
    }
}
