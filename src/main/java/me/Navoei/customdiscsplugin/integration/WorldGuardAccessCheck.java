package me.Navoei.customdiscsplugin.integration;

import com.sk89q.worldedit.bukkit.BukkitAdapter;
import com.sk89q.worldguard.LocalPlayer;
import com.sk89q.worldguard.WorldGuard;
import com.sk89q.worldguard.bukkit.WorldGuardPlugin;
import com.sk89q.worldguard.internal.platform.WorldGuardPlatform;
import com.sk89q.worldguard.protection.flags.Flags;

import org.bukkit.Location;
import org.bukkit.World;
import org.bukkit.entity.Player;

/**
 * WorldGuard USE permission check at the music center block position, with standard WorldGuard bypass handling.
 */
final class WorldGuardAccessCheck implements MusicCenterAccessService.AccessPredicate {

    @Override
    public boolean allows(Player player, Location blockLocation) {
        World world = blockLocation.getWorld();
        if (world == null) {
            return false;
        }
        WorldGuardPlugin plugin = WorldGuardPlugin.inst();
        if (plugin == null) {
            return false;
        }
        WorldGuardPlatform platform = WorldGuard.getInstance().getPlatform();
        if (platform == null) {
            return false;
        }
        LocalPlayer local = plugin.wrapPlayer(player);
        com.sk89q.worldedit.world.World worldEditWorld = BukkitAdapter.adapt(world);
        if (platform.getSessionManager().hasBypass(local, worldEditWorld)) {
            return true;
        }
        return platform.getRegionContainer().createQuery()
                .testBuild(BukkitAdapter.adapt(blockLocation), local, Flags.USE);
    }
}
