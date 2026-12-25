package me.Navoei.customdiscsplugin.integration;

import me.Navoei.customdiscsplugin.CustomDiscs;

import org.bukkit.Location;
import org.bukkit.entity.Player;
import org.bukkit.plugin.Plugin;
import org.bukkit.plugin.PluginManager;

import javax.annotation.Nullable;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.logging.Level;
import java.util.logging.Logger;

/**
 * Checks optional protection plugins for music center interactions. Every active provider is evaluated
 * independently; a provider that is present but not ready fails closed.
 */
public final class MusicCenterAccessService {

    @FunctionalInterface
    public interface AccessPredicate {
        boolean allows(Player player, Location blockLocation);
    }

    public record Provider(String name, @Nullable AccessPredicate predicate, boolean ready) {
        public Provider {
            Objects.requireNonNull(name, "name");
        }
    }

    public record Decision(boolean allowed, List<String> deniedProviders, List<String> failedProviders) {
        public Decision {
            deniedProviders = List.copyOf(Objects.requireNonNull(deniedProviders, "deniedProviders"));
            failedProviders = List.copyOf(Objects.requireNonNull(failedProviders, "failedProviders"));
        }
    }

    private final Logger logger;
    private final List<Provider> providers;

    public MusicCenterAccessService(Logger logger, List<Provider> providers) {
        this.logger = Objects.requireNonNull(logger, "logger");
        this.providers = List.copyOf(Objects.requireNonNull(providers, "providers"));
    }

    public static MusicCenterAccessService create(CustomDiscs plugin, Logger logger) {
        Objects.requireNonNull(plugin, "plugin");
        Objects.requireNonNull(logger, "logger");
        PluginManager pluginManager = plugin.getServer().getPluginManager();
        List<Provider> providers = new ArrayList<>();
        addProvider(providers, "Towny", pluginManager, logger,
                enabled -> new Provider("Towny", enabled ? new TownyAccessCheck() : null, enabled));
        addProvider(providers, "WorldGuard", pluginManager, logger,
                enabled -> new Provider("WorldGuard", enabled ? new WorldGuardAccessCheck() : null, enabled));
        return new MusicCenterAccessService(logger, providers);
    }

    private static void addProvider(List<Provider> providers, String pluginName, PluginManager pluginManager,
                                    Logger logger, ProviderFactory factory) {
        Plugin installed = pluginManager.getPlugin(pluginName);
        if (installed == null) {
            return;
        }
        boolean enabled = pluginManager.isPluginEnabled(pluginName);
        try {
            Provider provider = factory.create(enabled);
            providers.add(provider);
            if (!provider.ready()) {
                logger.warning("Music center access provider " + pluginName
                        + " is installed but not ready; music center actions will be denied");
            }
        } catch (LinkageError | RuntimeException e) {
            providers.add(new Provider(pluginName, null, false));
            logger.log(Level.WARNING, "Failed to initialize music center access provider " + pluginName
                    + "; music center actions will be denied", e);
        }
    }

    public Decision check(Player player, Location blockLocation) {
        Objects.requireNonNull(player, "player");
        Objects.requireNonNull(blockLocation, "blockLocation");
        List<String> denied = new ArrayList<>();
        List<String> failed = new ArrayList<>();
        for (Provider provider : providers) {
            if (!provider.ready() || provider.predicate() == null) {
                failed.add(provider.name());
                continue;
            }
            try {
                if (!provider.predicate().allows(player, blockLocation)) {
                    denied.add(provider.name());
                }
            } catch (LinkageError | RuntimeException e) {
                failed.add(provider.name());
                logger.log(Level.WARNING, "Music center access check failed provider=" + provider.name()
                        + " player=" + player.getUniqueId() + " world="
                        + (blockLocation.getWorld() == null ? "none" : blockLocation.getWorld().getName())
                        + " x=" + blockLocation.getBlockX() + " y=" + blockLocation.getBlockY()
                        + " z=" + blockLocation.getBlockZ(), e);
            }
        }
        return new Decision(denied.isEmpty() && failed.isEmpty(), denied, failed);
    }

    @FunctionalInterface
    private interface ProviderFactory {
        Provider create(boolean enabled);
    }
}
