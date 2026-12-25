package me.Navoei.customdiscsplugin.musiccenter.bukkit;

import org.bukkit.JukeboxSong;

/**
 * Resolves the numeric registry id expected by the vanilla record play and stop effects.
 */
@FunctionalInterface
public interface JukeboxSongIdResolver {

    /**
     * @return numeric jukebox song registry id, or -1 when it cannot be resolved
     */
    int resolveId(JukeboxSong song);
}
