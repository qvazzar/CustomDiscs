package me.Navoei.customdiscsplugin.musiccenter;

/**
 * Dispatches session transitions to the game thread owning the music center.
 */
@FunctionalInterface
public interface CenterPlaybackScheduler {

    void runOnGameThread(Runnable task);
}
