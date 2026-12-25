package me.Navoei.customdiscsplugin.musiccenter;

/**
 * Runtime storage failure in the music center database.
 */
public class MusicCenterStorageException extends RuntimeException {

    public MusicCenterStorageException(String message) {
        super(message);
    }

    public MusicCenterStorageException(String message, Throwable cause) {
        super(message, cause);
    }
}
