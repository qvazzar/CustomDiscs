package me.Navoei.customdiscsplugin.integration;

import me.Navoei.customdiscsplugin.CustomDiscs;
import me.Navoei.customdiscsplugin.language.Lang;
import me.Navoei.customdiscsplugin.musiccenter.bukkit.MusicCenterManager;

import io.th0rgal.oraxen.api.OraxenBlocks;
import io.th0rgal.oraxen.api.OraxenItems;
import io.th0rgal.oraxen.api.events.noteblock.OraxenNoteBlockBreakEvent;
import io.th0rgal.oraxen.api.events.noteblock.OraxenNoteBlockInteractEvent;
import io.th0rgal.oraxen.api.events.noteblock.OraxenNoteBlockPlaceEvent;
import io.th0rgal.oraxen.mechanics.provided.gameplay.noteblock.NoteBlockMechanic;
import io.th0rgal.oraxen.mechanics.provided.gameplay.noteblock.directional.DirectionalBlock;

import net.kyori.adventure.text.Component;
import net.kyori.adventure.text.serializer.legacy.LegacyComponentSerializer;

import org.bukkit.ExplosionResult;
import org.bukkit.Location;
import org.bukkit.block.Block;
import org.bukkit.entity.Player;
import org.bukkit.event.EventHandler;
import org.bukkit.event.EventPriority;
import org.bukkit.event.Listener;
import org.bukkit.event.block.Action;
import org.bukkit.event.block.BlockBreakEvent;
import org.bukkit.event.block.BlockExplodeEvent;
import org.bukkit.event.block.BlockPistonExtendEvent;
import org.bukkit.event.block.BlockPistonRetractEvent;
import org.bukkit.event.entity.EntityExplodeEvent;
import org.bukkit.event.world.ChunkLoadEvent;
import org.bukkit.event.world.ChunkUnloadEvent;
import org.bukkit.inventory.EquipmentSlot;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.logging.Logger;

/**
 * Optional Oraxen integration for the music center noteblock mechanic.
 * <p>
 * Kept in a separate class so Oraxen API classes are only loaded when Oraxen is installed.
 */
public class OraxenIntegration implements Listener {

    public static final String MUSIC_CENTER_ID = "music_center";

    private final CustomDiscs plugin;
    private final Logger pluginLogger;
    private final Map<Object, List<ExplosionCandidate>> explosionCenters = new ConcurrentHashMap<>();

    public OraxenIntegration(CustomDiscs plugin) {
        this.plugin = plugin;
        this.pluginLogger = plugin.getLogger();
    }

    public void logStatus() {
        NoteBlockMechanic mechanic = OraxenBlocks.getNoteBlockMechanic(MUSIC_CENTER_ID);
        if (OraxenItems.exists(MUSIC_CENTER_ID) && mechanic != null) {
            pluginLogger.info("Oraxen music center integration enabled: item id=" + MUSIC_CENTER_ID
                    + ", variation=" + mechanic.getCustomVariation());
        } else {
            pluginLogger.warning("Oraxen music center item '" + MUSIC_CENTER_ID
                    + "' is not configured as a note block; music center devices are disabled");
        }
    }

    public boolean isMusicCenterLocation(Location location) {
        if (location == null || location.getWorld() == null) {
            return false;
        }
        return isMusicCenter(location.getBlock());
    }

    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    public void onMusicCenterPlace(OraxenNoteBlockPlaceEvent event) {
        if (!isMusicCenter(event.getBlock())) return;
        pluginLogger.fine("Music center placed at " + formatLocation(event.getBlock().getLocation())
                + " by " + event.getPlayer().getName());
        MusicCenterManager manager = plugin.getMusicCenterManager();
        if (manager != null) {
            manager.onCenterPlaced(event.getBlock().getLocation());
        }
    }

    @EventHandler(priority = EventPriority.HIGHEST, ignoreCancelled = true)
    public void onMusicCenterInteract(OraxenNoteBlockInteractEvent event) {
        if (event.getAction() != Action.RIGHT_CLICK_BLOCK) return;
        if (event.getHand() != EquipmentSlot.HAND) return;
        if (!isMusicCenter(event.getBlock())) return;

        event.setCancelled(true);
        Player player = event.getPlayer();
        Component message = LegacyComponentSerializer.legacyAmpersand().deserialize(
                Lang.PREFIX.forPlayer(player) + Lang.MUSIC_CENTER_OPEN.forPlayer(player));
        player.sendMessage(message);
        MusicCenterManager manager = plugin.getMusicCenterManager();
        if (manager != null) {
            manager.onCenterInteract(event.getBlock().getLocation());
        }
    }

    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    public void onMusicCenterBreak(OraxenNoteBlockBreakEvent event) {
        if (!isMusicCenter(event.getBlock())) return;
        Location location = event.getBlock().getLocation();
        pluginLogger.fine("Music center break event at " + formatLocation(location)
                + " by " + event.getPlayer().getName());
        MusicCenterManager manager = plugin.getMusicCenterManager();
        if (manager != null) {
            manager.captureBreakCandidate(event.getBlock(), event.getPlayer().getUniqueId());
        }
    }

    @EventHandler(priority = EventPriority.MONITOR)
    public void onBlockBreakFinal(BlockBreakEvent event) {
        MusicCenterManager manager = plugin.getMusicCenterManager();
        if (manager != null) {
            manager.resolveBreakCandidate(event.getBlock(), event.isCancelled());
        }
    }

    @EventHandler(priority = EventPriority.LOWEST)
    public void onEntityExplosionSnapshot(EntityExplodeEvent event) {
        snapshotExplosion(event, event.blockList());
    }

    @EventHandler(priority = EventPriority.LOWEST)
    public void onBlockExplosionSnapshot(BlockExplodeEvent event) {
        snapshotExplosion(event, event.blockList());
    }

    @EventHandler(priority = EventPriority.MONITOR)
    public void onEntityExplosionProcess(EntityExplodeEvent event) {
        processExplosion(event, event.getExplosionResult(), event.isCancelled());
    }

    @EventHandler(priority = EventPriority.MONITOR)
    public void onBlockExplosionProcess(BlockExplodeEvent event) {
        processExplosion(event, event.getExplosionResult(), event.isCancelled());
    }

    @EventHandler(priority = EventPriority.HIGHEST, ignoreCancelled = true)
    public void onPistonExtend(BlockPistonExtendEvent event) {
        if (containsMusicCenter(event.getBlocks())) {
            event.setCancelled(true);
        }
    }

    @EventHandler(priority = EventPriority.HIGHEST, ignoreCancelled = true)
    public void onPistonRetract(BlockPistonRetractEvent event) {
        if (containsMusicCenter(event.getBlocks())) {
            event.setCancelled(true);
        }
    }

    @EventHandler(priority = EventPriority.MONITOR)
    public void onChunkLoad(ChunkLoadEvent event) {
        MusicCenterManager manager = plugin.getMusicCenterManager();
        if (manager != null) {
            manager.onChunkLoad(event.getChunk());
        }
    }

    @EventHandler(priority = EventPriority.MONITOR)
    public void onChunkUnload(ChunkUnloadEvent event) {
        MusicCenterManager manager = plugin.getMusicCenterManager();
        if (manager != null) {
            manager.onChunkUnload(event.getChunk());
        }
    }

    private void snapshotExplosion(Object eventKey, List<Block> blocks) {
        MusicCenterManager manager = plugin.getMusicCenterManager();
        if (manager == null) {
            return;
        }
        List<ExplosionCandidate> centers = new ArrayList<>();
        for (Block block : blocks) {
            if (!isMusicCenter(block)) {
                continue;
            }
            manager.readCenterInstance(block).ifPresent(instanceId ->
                    centers.add(new ExplosionCandidate(block.getLocation().clone(), instanceId)));
        }
        if (!centers.isEmpty()) {
            explosionCenters.put(eventKey, centers);
        }
    }

    private void processExplosion(Object eventKey, ExplosionResult result, boolean cancelled) {
        List<ExplosionCandidate> centers = explosionCenters.remove(eventKey);
        if (centers == null || cancelled) {
            return;
        }
        if (result != ExplosionResult.DESTROY && result != ExplosionResult.DESTROY_WITH_DECAY) {
            return;
        }
        MusicCenterManager manager = plugin.getMusicCenterManager();
        if (manager == null) {
            return;
        }
        for (ExplosionCandidate candidate : centers) {
            Location location = candidate.location();
            // Oraxen removes and drops the block at HIGHEST before MONITOR. If the block is still a music center, it
            // was protected (for example blast resistant) or the explosion did not destroy it.
            if (isMusicCenter(location.getBlock())) {
                continue;
            }
            manager.onCenterExplosionDestroyed(location, candidate.instanceId());
        }
    }

    private boolean containsMusicCenter(List<Block> blocks) {
        for (Block block : blocks) {
            if (isMusicCenter(block)) {
                return true;
            }
        }
        return false;
    }

    private boolean isMusicCenter(Block block) {
        if (block == null) return false;
        NoteBlockMechanic mechanic = OraxenBlocks.getNoteBlockMechanic(block);
        if (mechanic == null) return false;
        if (mechanic.isDirectional()) {
            DirectionalBlock directional = mechanic.getDirectional();
            if (!directional.isParentBlock()) {
                mechanic = directional.getParentMechanic();
                if (mechanic == null) return false;
            }
        }
        return MUSIC_CENTER_ID.equals(mechanic.getItemID());
    }

    private String formatLocation(Location location) {
        return location.getWorld().getName() + " " + location.getBlockX() + " "
                + location.getBlockY() + " " + location.getBlockZ();
    }

    private record ExplosionCandidate(Location location, UUID instanceId) {
    }
}
