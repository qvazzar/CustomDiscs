package me.Navoei.customdiscsplugin.integration;

import me.Navoei.customdiscsplugin.CustomDiscs;
import me.Navoei.customdiscsplugin.language.Lang;

import io.th0rgal.oraxen.api.OraxenBlocks;
import io.th0rgal.oraxen.api.OraxenItems;
import io.th0rgal.oraxen.api.events.noteblock.OraxenNoteBlockBreakEvent;
import io.th0rgal.oraxen.api.events.noteblock.OraxenNoteBlockInteractEvent;
import io.th0rgal.oraxen.api.events.noteblock.OraxenNoteBlockPlaceEvent;
import io.th0rgal.oraxen.mechanics.provided.gameplay.noteblock.NoteBlockMechanic;
import io.th0rgal.oraxen.mechanics.provided.gameplay.noteblock.directional.DirectionalBlock;

import net.kyori.adventure.text.Component;
import net.kyori.adventure.text.serializer.legacy.LegacyComponentSerializer;

import org.bukkit.Location;
import org.bukkit.block.Block;
import org.bukkit.entity.Player;
import org.bukkit.event.EventHandler;
import org.bukkit.event.EventPriority;
import org.bukkit.event.Listener;
import org.bukkit.event.block.Action;
import org.bukkit.inventory.EquipmentSlot;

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

    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    public void onMusicCenterPlace(OraxenNoteBlockPlaceEvent event) {
        if (!isMusicCenter(event.getBlock())) return;
        pluginLogger.fine("Music center placed at " + formatLocation(event.getBlock().getLocation())
                + " by " + event.getPlayer().getName());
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
    }

    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    public void onMusicCenterBreak(OraxenNoteBlockBreakEvent event) {
        if (!isMusicCenter(event.getBlock())) return;
        pluginLogger.fine("Music center break event at " + formatLocation(event.getBlock().getLocation())
                + " by " + event.getPlayer().getName());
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
}
