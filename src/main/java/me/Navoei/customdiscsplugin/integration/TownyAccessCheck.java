package me.Navoei.customdiscsplugin.integration;

import com.palmergames.bukkit.towny.TownyAPI;
import com.palmergames.bukkit.towny.object.TownyPermission;
import com.palmergames.bukkit.towny.utils.PlayerCacheUtil;

import org.bukkit.Location;
import org.bukkit.Material;
import org.bukkit.World;
import org.bukkit.entity.Player;

/**
 * Towny SWITCH permission check for the music center block position.
 */
final class TownyAccessCheck implements MusicCenterAccessService.AccessPredicate {

    @Override
    public boolean allows(Player player, Location blockLocation) {
        World world = blockLocation.getWorld();
        if (world == null) {
            return false;
        }
        TownyAPI api = TownyAPI.getInstance();
        if (api == null) {
            return false;
        }
        if (!api.isTownyWorld(world)) {
            return true;
        }
        return PlayerCacheUtil.getCachePermission(player, blockLocation, Material.NOTE_BLOCK,
                TownyPermission.ActionType.SWITCH);
    }
}
