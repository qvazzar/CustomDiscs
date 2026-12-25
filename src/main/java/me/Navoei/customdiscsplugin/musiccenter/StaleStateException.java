package me.Navoei.customdiscsplugin.musiccenter;

/**
 * Thrown when a save uses an outdated center state version.
 */
public class StaleStateException extends MusicCenterStorageException {

    public StaleStateException(String message) {
        super(message);
    }
}
