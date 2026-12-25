package me.Navoei.customdiscsplugin.musiccenter;

/**
 * Resolves a stored disc snapshot into a playback track. Implementations that use Bukkit must run on the game thread.
 */
@FunctionalInterface
public interface CenterTrackResolver {

    TrackResolution resolve(DiscRecord disc);
}
