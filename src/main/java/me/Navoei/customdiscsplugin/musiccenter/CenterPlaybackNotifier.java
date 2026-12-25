package me.Navoei.customdiscsplugin.musiccenter;

/**
 * Reports playback problems to players near the center using localized messages. Called on the game thread.
 */
@FunctionalInterface
public interface CenterPlaybackNotifier {

    void trackUnavailable(CenterPosition position, String title, CenterTrackProblem problem, String detail);
}
