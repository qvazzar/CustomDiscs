package me.Navoei.customdiscsplugin.musiccenter.bukkit;

import com.destroystokyo.paper.MaterialTags;

import org.bukkit.inventory.ItemStack;

/**
 * Accepts both vanilla music discs and CustomDiscs discs, since both use a music disc material.
 */
public final class MusicCenterDiscEligibility {

    private MusicCenterDiscEligibility() {
    }

    public static boolean isSupportedDisc(ItemStack itemStack) {
        if (itemStack == null || itemStack.getType().isAir() || itemStack.getAmount() <= 0) {
            return false;
        }
        return MaterialTags.MUSIC_DISCS.isTagged(itemStack.getType());
    }
}
