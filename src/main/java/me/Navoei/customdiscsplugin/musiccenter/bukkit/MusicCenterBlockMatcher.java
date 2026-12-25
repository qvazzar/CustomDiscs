package me.Navoei.customdiscsplugin.musiccenter.bukkit;

import org.bukkit.Location;

/**
 * Checks whether the world block at the location is still a music center. Implemented by the Oraxen integration.
 */
@FunctionalInterface
public interface MusicCenterBlockMatcher {

    boolean isMusicCenter(Location location);
}
