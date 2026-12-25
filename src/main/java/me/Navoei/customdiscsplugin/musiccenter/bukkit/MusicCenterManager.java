package me.Navoei.customdiscsplugin.musiccenter.bukkit;

import me.Navoei.customdiscsplugin.CustomDiscs;
import me.Navoei.customdiscsplugin.integration.MusicCenterAccessService;
import me.Navoei.customdiscsplugin.language.Lang;
import me.Navoei.customdiscsplugin.musiccenter.CenterLoadState;
import me.Navoei.customdiscsplugin.musiccenter.CenterPosition;
import me.Navoei.customdiscsplugin.musiccenter.CenterRecord;
import me.Navoei.customdiscsplugin.musiccenter.CenterSession;
import me.Navoei.customdiscsplugin.musiccenter.CenterStatus;
import me.Navoei.customdiscsplugin.musiccenter.ExchangeResult;
import me.Navoei.customdiscsplugin.musiccenter.ExchangeStatus;
import me.Navoei.customdiscsplugin.musiccenter.JournalEntry;
import me.Navoei.customdiscsplugin.musiccenter.JournalItem;
import me.Navoei.customdiscsplugin.musiccenter.MusicCenterDatabase;
import me.Navoei.customdiscsplugin.musiccenter.MusicCenterExchangeService;
import me.Navoei.customdiscsplugin.musiccenter.MusicCenterLibrary;
import me.Navoei.customdiscsplugin.musiccenter.MusicCenterRepository;

import io.papermc.paper.threadedregions.scheduler.RegionScheduler;

import org.bukkit.Chunk;
import org.bukkit.Location;
import org.bukkit.World;
import org.bukkit.block.Block;
import org.bukkit.entity.Item;
import org.bukkit.entity.Player;
import org.bukkit.inventory.ItemStack;

import net.kyori.adventure.text.Component;
import net.kyori.adventure.text.serializer.legacy.LegacyComponentSerializer;

import java.io.File;
import java.nio.file.Path;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.Supplier;
import java.util.logging.Level;
import java.util.logging.Logger;

/**
 * Bukkit lifecycle adapter of the music center. All Bukkit API calls happen on the game thread; SQLite work runs on
 * the serialized database thread, mirroring the single-thread audio executor of the plugin.
 */
public final class MusicCenterManager {

    private static final long SHUTDOWN_TIMEOUT_SECONDS = 10L;
    private static final String DATABASE_FILE_NAME = "musiccenter.db";

    private final CustomDiscs plugin;
    private final Logger logger;
    private final Path databasePath;
    private final ExecutorService databaseExecutor;
    private final Object lifecycleLock = new Object();
    private final MusicCenterBlockMarker blockMarker;
    private final RegionScheduler regionScheduler;
    private final ConcurrentHashMap<CenterPosition, AtomicLong> positionEpochs = new ConcurrentHashMap<>();
    private final ConcurrentHashMap<CenterPosition, PendingBreak> pendingBreaks = new ConcurrentHashMap<>();

    private volatile MusicCenterBlockMatcher blockMatcher;
    private volatile boolean available;
    private volatile boolean acceptingTasks;

    private MusicCenterDatabase database;
    private MusicCenterRepository repository;
    private MusicCenterLibrary library;
    private MusicCenterExchangeService exchangeService;
    private MusicCenterPlayerExchange playerExchange;
    private MusicCenterPlaybackManager playbackManager;
    private MusicCenterMenuManager menuManager;
    private MusicCenterAccessService accessService;

    public MusicCenterManager(CustomDiscs plugin, Logger logger) {
        this.plugin = Objects.requireNonNull(plugin, "plugin");
        this.logger = Objects.requireNonNull(logger, "logger");
        this.databasePath = new File(plugin.getDataFolder(), DATABASE_FILE_NAME).toPath();
        this.blockMarker = new MusicCenterBlockMarker(plugin);
        this.regionScheduler = plugin.getServer().getRegionScheduler();
        this.databaseExecutor = Executors.newSingleThreadExecutor(runnable -> {
            Thread thread = new Thread(runnable, "MusicCenterDatabaseThread");
            thread.setDaemon(true);
            return thread;
        });
    }

    public void initialize() {
        synchronized (lifecycleLock) {
            try {
                database = MusicCenterDatabase.open(databasePath, logger);
                repository = new MusicCenterRepository(database, logger);
                library = new MusicCenterLibrary(repository, logger);
                playbackManager = new MusicCenterPlaybackManager(plugin, this, library, repository, logger);
                exchangeService = new MusicCenterExchangeService(repository, library, logger, this::notifyLibraryChanged);
                playerExchange = new MusicCenterPlayerExchange(this, exchangeService, logger);
                accessService = MusicCenterAccessService.create(plugin, logger);
                menuManager = new MusicCenterMenuManager(plugin, this, logger);
                List<JournalEntry> recovered = exchangeService.recoverInterruptedOperations();
                if (!recovered.isEmpty()) {
                    logger.warning("Recovered " + recovered.size()
                            + " interrupted music center operations as disputed; reconciliation required");
                }
                available = true;
                acceptingTasks = true;
                logger.info("Music center database ready: " + DATABASE_FILE_NAME);
            } catch (RuntimeException e) {
                logger.log(Level.SEVERE, "Failed to initialize music center database; music centers are disabled", e);
                available = false;
                acceptingTasks = false;
                if (database != null) {
                    database.close();
                    database = null;
                }
            }
        }
    }

    public void setBlockMatcher(MusicCenterBlockMatcher blockMatcher) {
        this.blockMatcher = blockMatcher;
    }

    public boolean isAvailable() {
        return available;
    }

    public MusicCenterExchangeService exchangeService() {
        return exchangeService;
    }

    public MusicCenterPlayerExchange playerExchange() {
        return playerExchange;
    }

    public MusicCenterLibrary library() {
        return library;
    }

    public MusicCenterPlaybackManager playbackManager() {
        return playbackManager;
    }

    public MusicCenterAccessService accessService() {
        return accessService;
    }

    public boolean isMusicCenterLocation(Location location) {
        if (!isAvailable() || blockMatcher == null || location == null || location.getWorld() == null) {
            return false;
        }
        try {
            return blockMatcher.isMusicCenter(location);
        } catch (RuntimeException e) {
            logger.log(Level.FINE, "Could not check music center block at " + formatLocation(location), e);
            return false;
        }
    }

    public MusicCenterMenuManager menuManager() {
        return menuManager;
    }

    public void closeMenus() {
        MusicCenterMenuManager menus = menuManager;
        if (menus != null) {
            menus.closeAll();
        }
    }

    public void onCenterPlaybackStateChanged(UUID centerId) {
        MusicCenterMenuManager menus = menuManager;
        if (menus != null) {
            menus.onCenterStateChanged(centerId);
        }
    }

    private void notifyLibraryChanged(UUID centerId) {
        MusicCenterPlaybackManager playback = playbackManager;
        if (playback != null) {
            playback.onLibraryChanged(centerId);
        }
        MusicCenterMenuManager menus = menuManager;
        if (menus != null) {
            menus.onCenterStateChanged(centerId);
        }
    }

    public MusicCenterRepository repository() {
        return repository;
    }

    public Optional<UUID> readCenterInstance(Block block) {
        if (block == null || block.getWorld() == null) {
            return Optional.empty();
        }
        return blockMarker.read(block);
    }

    /**
     * Captures the world instance UUID before Oraxen removes the block. The actual destruction is confirmed only by
     * the final Bukkit block break event after the event cancellation result is known.
     */
    public void captureBreakCandidate(Block block, UUID playerId) {
        if (block == null || block.getWorld() == null) {
            return;
        }
        Optional<UUID> marker = blockMarker.read(block);
        if (marker.isEmpty()) {
            logger.warning("Music center break at " + formatLocation(block.getLocation())
                    + " has no world instance marker; contents remain in the database for recovery");
            return;
        }
        pendingBreaks.put(positionOf(block.getLocation()), new PendingBreak(marker.get(), playerId));
    }

    public void resolveBreakCandidate(Block block, boolean cancelled) {
        if (block == null || block.getWorld() == null) {
            return;
        }
        CenterPosition position = positionOf(block.getLocation());
        PendingBreak pending = pendingBreaks.remove(position);
        if (pending == null || cancelled) {
            return;
        }
        if (!block.getWorld().isChunkLoaded(block.getX() >> 4, block.getZ() >> 4)) {
            return;
        }
        Optional<UUID> currentMarker = blockMarker.read(block);
        boolean oldBlockStillPresent = currentMarker.filter(pending.instanceId()::equals).isPresent()
                && blockMatcher != null && blockMatcher.isMusicCenter(block.getLocation());
        if (oldBlockStillPresent) {
            return;
        }
        blockMarker.clear(block, pending.instanceId());
        onCenterBroken(block.getLocation(), pending.instanceId(), pending.playerId());
    }

    public void onCenterExplosionDestroyed(Location location, UUID instanceId) {
        if (location == null || location.getWorld() == null || instanceId == null) {
            return;
        }
        if (!location.getWorld().isChunkLoaded(location.getBlockX() >> 4, location.getBlockZ() >> 4)) {
            return;
        }
        blockMarker.clear(location.getBlock(), instanceId);
        onCenterBroken(location, instanceId, null);
    }

    public CompletableFuture<CenterSession> loadCenterAsync(CenterPosition position) {
        Objects.requireNonNull(position, "position");
        CompletableFuture<CenterSession> future = new CompletableFuture<>();
        if (!isAvailable() || blockMatcher == null) {
            future.completeExceptionally(new IllegalStateException("Music center storage is unavailable"));
            return future;
        }
        World world = plugin.getServer().getWorld(position.worldId());
        if (world == null || !world.isChunkLoaded(position.chunkX(), position.chunkZ())) {
            future.completeExceptionally(new IllegalStateException("Chunk is not loaded: " + position));
            return future;
        }
        Location location = new Location(world, position.x(), position.y(), position.z());
        if (!blockMatcher.isMusicCenter(location)) {
            future.completeExceptionally(new IllegalStateException("No music center at " + position));
            return future;
        }
        UUID instanceId = blockMarker.read(location.getBlock())
                .orElseGet(() -> {
                    UUID id = UUID.randomUUID();
                    blockMarker.write(location.getBlock(), id);
                    return id;
                });
        scheduleInstanceLoad(position, instanceId, location, true, future);
        return future;
    }

    /**
     * Runs a pure snapshot task on the serialized database thread. Use it from future GUI code to invoke the exchange
     * service without blocking the game thread; Bukkit API must only be touched in the game thread callback.
     */
    public <T> CompletableFuture<T> submitDatabaseTask(String context, Supplier<T> task) {
        Objects.requireNonNull(context, "context");
        Objects.requireNonNull(task, "task");
        CompletableFuture<T> future = new CompletableFuture<>();
        boolean accepted = runDatabase(context, () -> {
            try {
                future.complete(task.get());
            } catch (RuntimeException e) {
                future.completeExceptionally(e);
                throw e;
            }
        });
        if (!accepted) {
            future.completeExceptionally(new IllegalStateException("Music center storage is unavailable"));
        }
        return future;
    }

    /**
     * Schedules Bukkit work on the owning region of the location using the project scheduler.
     */
    public boolean scheduleOnGameThread(Location location, String context, Runnable task) {
        Objects.requireNonNull(task, "task");
        return runOnGameThread(location, context, task);
    }

    /**
     * Verifies on the game thread that a loaded center instance is still the same block in a loaded chunk.
     */
    public boolean isCenterInstanceIntact(UUID centerId) {
        if (!isAvailable() || blockMatcher == null || centerId == null || library == null) {
            return false;
        }
        CenterSession session = library.findById(centerId).orElse(null);
        if (session == null || !session.isReady() || session.center() == null
                || session.center().status() != CenterStatus.ACTIVE) {
            return false;
        }
        CenterPosition position = session.position();
        World world = plugin.getServer().getWorld(position.worldId());
        if (world == null || !world.isChunkLoaded(position.chunkX(), position.chunkZ())) {
            return false;
        }
        Location location = new Location(world, position.x(), position.y(), position.z());
        if (!blockMatcher.isMusicCenter(location)) {
            return false;
        }
        return blockMarker.read(location.getBlock()).filter(centerId::equals).isPresent();
    }

    public void shutdown() {
        synchronized (lifecycleLock) {
            if (!available && database == null) {
                return;
            }
            acceptingTasks = false;
            if (menuManager != null) {
                menuManager.closeAll();
                menuManager = null;
            }
            if (playbackManager != null) {
                playbackManager.shutdown();
                playbackManager = null;
            }
            if (library != null) {
                library.clear();
            }
            databaseExecutor.shutdown();
            try {
                if (!databaseExecutor.awaitTermination(SHUTDOWN_TIMEOUT_SECONDS, TimeUnit.SECONDS)) {
                    logger.warning("Music center database tasks did not finish in "
                            + SHUTDOWN_TIMEOUT_SECONDS + " seconds");
                    databaseExecutor.shutdownNow();
                }
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                databaseExecutor.shutdownNow();
            }
            if (database != null) {
                database.close();
                database = null;
            }
            available = false;
            logger.info("Music center database closed");
        }
    }

    public void verifyAllActiveCenters() {
        if (!isAvailable() || blockMatcher == null) {
            return;
        }
        Map<UUID, World> worlds = new HashMap<>();
        for (World world : plugin.getServer().getWorlds()) {
            worlds.put(world.getUID(), world);
        }
        runDatabase("verify active centers", () -> {
            List<CenterRecord> records = repository.findActiveCenters();
            if (records.isEmpty()) {
                return;
            }
            for (CenterRecord record : records) {
                World world = worlds.get(record.position().worldId());
                if (world == null) {
                    continue;
                }
                CenterPosition position = record.position();
                runOnGameThreadChunk(world, position.chunkX(), position.chunkZ(),
                        "verify center " + record.id(), () -> {
                            if (!isAvailable()) {
                                return;
                            }
                            World currentWorld = plugin.getServer().getWorld(position.worldId());
                            if (currentWorld == null
                                    || !currentWorld.isChunkLoaded(position.chunkX(), position.chunkZ())) {
                                return;
                            }
                            Location location = new Location(currentWorld,
                                    position.x(), position.y(), position.z());
                            verifyCenterBlock(record, location);
                        });
            }
        });
    }

    public void onCenterPlaced(Location location) {
        if (!isAvailable() || location.getWorld() == null || blockMatcher == null) {
            return;
        }
        Location copy = location.clone();
        CenterPosition position = positionOf(copy);
        UUID instanceId = UUID.randomUUID();
        blockMarker.write(copy.getBlock(), instanceId);
        scheduleInstanceLoad(position, instanceId, copy, true, null);
    }

    public void openMenu(Player player, Location location) {
        if (player == null || location == null || location.getWorld() == null) {
            return;
        }
        if (!isAvailable() || blockMatcher == null) {
            sendMenuMessage(player, Lang.MUSIC_CENTER_NOT_READY);
            return;
        }
        Location copy = location.clone();
        if (!blockMatcher.isMusicCenter(copy)) {
            return;
        }
        CenterPosition position = positionOf(copy);
        CenterSession existing = library.findByPosition(position).orElse(null);
        UUID existingId = existing != null && existing.isReady() && existing.center() != null
                ? existing.center().id() : null;
        if (existingId != null && existing.center().status() == CenterStatus.ACTIVE
                && blockMarker.read(copy.getBlock()).filter(existingId::equals).isPresent()) {
            openMenuNow(player, existingId, copy);
            return;
        }
        loadCenterAsync(position).whenComplete((loaded, error) -> {
            if (error != null || loaded == null || !loaded.isReady() || loaded.center() == null
                    || loaded.center().status() != CenterStatus.ACTIVE) {
                scheduleMenuMessage(player, copy, Lang.MUSIC_CENTER_NOT_READY);
                return;
            }
            UUID centerId = loaded.center().id();
            if (!scheduleOnGameThread(copy, "open music center menu " + centerId, () -> {
                if (!player.isOnline()) {
                    return;
                }
                if (!isCenterInstanceIntact(centerId)) {
                    sendMenuMessage(player, Lang.MUSIC_CENTER_NOT_READY);
                    return;
                }
                if (!hasMenuAccess(player, copy)) {
                    return;
                }
                MusicCenterMenuManager menus = menuManager;
                if (menus != null) {
                    menus.open(player, centerId);
                }
            })) {
                logger.warning("Failed to schedule music center menu open for center " + centerId);
            }
        });
    }

    private void openMenuNow(Player player, UUID centerId, Location location) {
        if (!player.isOnline() || !isCenterInstanceIntact(centerId)) {
            sendMenuMessage(player, Lang.MUSIC_CENTER_NOT_READY);
            return;
        }
        if (!hasMenuAccess(player, location)) {
            return;
        }
        MusicCenterMenuManager menus = menuManager;
        if (menus != null) {
            menus.open(player, centerId);
        }
    }

    private boolean hasMenuAccess(Player player, Location location) {
        MusicCenterAccessService access = accessService;
        if (access == null) {
            sendMenuMessage(player, Lang.MUSIC_CENTER_ACCESS_DENIED);
            return false;
        }
        MusicCenterAccessService.Decision decision = access.check(player, location);
        if (!decision.allowed()) {
            if (CustomDiscs.isDebugMode()) {
                logger.info("Music center access denied player=" + player.getUniqueId()
                        + " world=" + (location.getWorld() == null ? "none" : location.getWorld().getName())
                        + " x=" + location.getBlockX() + " y=" + location.getBlockY()
                        + " z=" + location.getBlockZ()
                        + " denied=" + String.join(",", decision.deniedProviders())
                        + " failed=" + String.join(",", decision.failedProviders()));
            }
            sendMenuMessage(player, Lang.MUSIC_CENTER_ACCESS_DENIED);
            return false;
        }
        return true;
    }

    private void scheduleMenuMessage(Player player, Location location, Lang key) {
        if (!scheduleOnGameThread(location, "send music center menu message", () -> {
            if (player.isOnline()) {
                sendMenuMessage(player, key);
            }
        })) {
            logger.fine("Failed to schedule music center menu message for player " + player.getUniqueId());
        }
    }

    private void sendMenuMessage(Player player, Lang lang) {
        Component message = LegacyComponentSerializer.legacyAmpersand()
                .deserialize(Lang.PREFIX.forPlayer(player) + lang.forPlayer(player));
        player.sendMessage(message);
    }

    public void onCenterBroken(Location location, UUID instanceId, UUID playerId) {
        if (!isAvailable() || location.getWorld() == null || instanceId == null) {
            return;
        }
        if (menuManager != null) {
            menuManager.closeCenter(instanceId);
        }
        if (playbackManager != null) {
            playbackManager.unloadCenter(instanceId);
        }
        Location dropLocation = location.clone();
        CenterPosition position = positionOf(dropLocation);
        runDatabase("prepare destruction instance=" + instanceId + " at " + describe(position), () -> {
            ExchangeResult result = exchangeService.beginDestroy(position, instanceId, playerId);
            if (!result.isSuccess()) {
                if (result.status() != ExchangeStatus.REJECTED_NOT_FOUND) {
                    logger.warning("Failed to prepare music center destruction instance=" + instanceId
                            + " at " + describe(position) + ": " + result.message());
                }
                return;
            }
            JournalEntry operation = result.operation();
            runOnGameThread(dropLocation, "drop music center contents",
                    () -> dropDestroyedContents(operation, dropLocation, instanceId));
        });
    }

    public void onChunkLoad(Chunk chunk) {
        if (!isAvailable() || blockMatcher == null || library == null) {
            return;
        }
        World world = chunk.getWorld();
        UUID worldId = world.getUID();
        int chunkX = chunk.getX();
        int chunkZ = chunk.getZ();
        Location chunkLocation = new Location(world, chunkX << 4, 0, chunkZ << 4);
        runDatabase("query chunk centers " + chunkX + "," + chunkZ, () -> {
            List<CenterRecord> records = repository.findActiveCentersInChunk(worldId, chunkX, chunkZ);
            if (records.isEmpty()) {
                return;
            }
            runOnGameThread(chunkLocation, "verify chunk centers " + chunkX + "," + chunkZ, () -> {
                if (!isAvailable() || blockMatcher == null) {
                    return;
                }
                World currentWorld = plugin.getServer().getWorld(worldId);
                if (currentWorld == null || !currentWorld.isChunkLoaded(chunkX, chunkZ)) {
                    return;
                }
                for (CenterRecord record : records) {
                    CenterPosition position = record.position();
                    if (!currentWorld.isChunkLoaded(position.chunkX(), position.chunkZ())) {
                        continue;
                    }
                    Location location = new Location(currentWorld,
                            position.x(), position.y(), position.z());
                    verifyCenterBlock(record, location);
                }
            });
        });
    }

    public void onChunkUnload(Chunk chunk) {
        if (!isAvailable() || library == null || blockMatcher == null) {
            return;
        }
        World world = chunk.getWorld();
        int chunkX = chunk.getX();
        int chunkZ = chunk.getZ();
        UUID worldId = world.getUID();
        List<CenterSession> sessions = library.sessionsInChunk(worldId, chunkX, chunkZ);
        for (CenterSession session : sessions) {
            CenterPosition position = session.position();
            UUID centerId = session.center() == null ? null : session.center().id();
            if (centerId != null && menuManager != null) {
                menuManager.closeCenter(centerId);
            }
            if (centerId != null && playbackManager != null) {
                playbackManager.unloadCenter(centerId);
            }
            bumpPositionEpoch(position);
            if (world.isChunkLoaded(chunkX, chunkZ)) {
                Location location = new Location(world, position.x(), position.y(), position.z());
                boolean stillCenter = true;
                Optional<UUID> marker = Optional.empty();
                try {
                    stillCenter = blockMatcher.isMusicCenter(location);
                    marker = blockMarker.read(location.getBlock());
                } catch (RuntimeException e) {
                    logger.log(Level.FINE, "Could not verify music center on chunk unload at "
                            + describe(position), e);
                }
                if (!stillCenter || (centerId != null && marker.filter(centerId::equals).isEmpty())) {
                    if (centerId != null) {
                        UUID detachedId = centerId;
                        runDatabase("detach center " + detachedId, () -> {
                            repository.detachCenter(detachedId);
                            library.removeSession(detachedId);
                            logger.warning("Music center record " + detachedId + " at " + describe(position)
                                    + " has no matching block on chunk unload; library preserved as detached");
                        });
                    }
                    if (centerId != null && marker.filter(centerId::equals).isPresent()) {
                        blockMarker.clear(location.getBlock(), centerId);
                    }
                }
            }
            if (centerId != null) {
                library.removeSession(centerId);
            } else {
                library.removeAt(position);
            }
        }
    }

    private void scheduleInstanceLoad(CenterPosition position, UUID instanceId, Location location,
                                      boolean bumpEpoch, CompletableFuture<CenterSession> future) {
        long epoch = bumpEpoch ? bumpPositionEpoch(position) : currentPositionEpoch(position);
        Location copy = location.clone();
        library.beginLoading(position, instanceId);
        runDatabase("load center instance " + instanceId + " at " + describe(position), () -> {
            CenterSession prepared = library.prepareForInstance(position, instanceId);
            runOnGameThread(copy, "publish center instance " + instanceId,
                    () -> publishPrepared(copy, position, instanceId, epoch, prepared, future));
        });
    }

    private void publishPrepared(Location location, CenterPosition position, UUID instanceId,
                                 long expectedEpoch, CenterSession prepared,
                                 CompletableFuture<CenterSession> future) {
        if (!isAvailable() || blockMatcher == null) {
            if (future != null) {
                future.completeExceptionally(new IllegalStateException("Music center storage is unavailable"));
            }
            return;
        }
        if (currentPositionEpoch(position) != expectedEpoch) {
            if (future != null) {
                future.completeExceptionally(new IllegalStateException("Stale center load callback"));
            }
            return;
        }
        World world = plugin.getServer().getWorld(position.worldId());
        if (world == null || !world.isChunkLoaded(position.chunkX(), position.chunkZ())) {
            if (future != null) {
                future.completeExceptionally(new IllegalStateException("Chunk is not loaded: " + position));
            }
            return;
        }
        Location currentLocation = new Location(world, position.x(), position.y(), position.z());
        if (!blockMatcher.isMusicCenter(currentLocation)) {
            UUID centerId = instanceId;
            if (menuManager != null) {
                menuManager.closeCenter(centerId);
            }
            if (playbackManager != null) {
                playbackManager.unloadCenter(centerId);
            }
            runDatabase("detach missing center " + centerId, () -> {
                repository.detachCenter(centerId);
                library.removeSession(centerId);
            });
            if (future != null) {
                future.completeExceptionally(new IllegalStateException("Music center block is missing: " + position));
            }
            return;
        }
        Optional<UUID> marker = blockMarker.read(currentLocation.getBlock());
        if (marker.isEmpty() || !marker.get().equals(instanceId)) {
            if (future != null) {
                future.completeExceptionally(new IllegalStateException("Stale music center instance: " + instanceId));
            }
            return;
        }
        CenterSession validated = library.validateSession(prepared, MusicCenterManager::isValidItemSnapshot);
        if (currentPositionEpoch(position) != expectedEpoch
                || !world.isChunkLoaded(position.chunkX(), position.chunkZ())) {
            if (future != null) {
                future.completeExceptionally(new IllegalStateException("Chunk unloaded during center load"));
            }
            return;
        }
        library.publishLoaded(position, instanceId, validated);
        if (playbackManager != null
                && library.findById(instanceId).map(current -> current == validated).orElse(false)) {
            playbackManager.onCenterLoaded(validated);
        }
        if (validated.state() == CenterLoadState.FAILED) {
            logger.warning("Music center " + instanceId + " at " + describe(position)
                    + " could not be loaded; content changes stay blocked: " + validated.error());
        }
        if (future != null) {
            future.complete(validated);
        }
    }

    private void verifyCenterBlock(CenterRecord record, Location location) {
        if (!isAvailable() || blockMatcher == null) {
            return;
        }
        World world = location.getWorld();
        CenterPosition position = record.position();
        if (world == null || !world.isChunkLoaded(position.chunkX(), position.chunkZ())) {
            return;
        }
        if (!blockMatcher.isMusicCenter(location)) {
            Optional<UUID> marker = blockMarker.read(location.getBlock());
            if (marker.filter(record.id()::equals).isPresent()) {
                blockMarker.clear(location.getBlock(), record.id());
            }
            UUID centerId = record.id();
            if (menuManager != null) {
                menuManager.closeCenter(centerId);
            }
            if (playbackManager != null) {
                playbackManager.unloadCenter(centerId);
            }
            runDatabase("detach center " + centerId, () -> {
                repository.detachCenter(centerId);
                library.removeSession(centerId);
                logger.warning("Music center record " + centerId + " at " + describe(position)
                        + " has no matching block; library preserved as detached");
            });
            return;
        }
        UUID instanceId = blockMarker.read(location.getBlock()).orElseGet(() -> {
            UUID id = UUID.randomUUID();
            blockMarker.write(location.getBlock(), id);
            return id;
        });
        CenterSession existing = library.findById(instanceId).orElse(null);
        if (existing != null && existing.isReady() && existing.position().equals(position)) {
            return;
        }
        scheduleInstanceLoad(position, instanceId, location, true, null);
    }

    private void dropDestroyedContents(JournalEntry operation, Location location, UUID instanceId) {
        if (!isAvailable()) {
            logger.warning("Skipping music center content drop during shutdown journal=" + operation.id()
                    + "; operation stays unconfirmed for reconciliation");
            return;
        }
        World world = location.getWorld();
        if (world == null || !world.isChunkLoaded(location.getBlockX() >> 4, location.getBlockZ() >> 4)) {
            disputeDestroyedContents(operation, "Chunk or world is no longer loaded before drop");
            return;
        }
        Location currentLocation = new Location(world, location.getBlockX(), location.getBlockY(), location.getBlockZ());
        Optional<UUID> marker = blockMarker.read(currentLocation.getBlock());
        if (blockMatcher != null && blockMatcher.isMusicCenter(currentLocation)
                && marker.filter(instanceId::equals).isPresent()) {
            disputeDestroyedContents(operation, "Music center instance is still present; destruction not confirmed");
            return;
        }
        if (playbackManager != null) {
            playbackManager.unloadCenter(operation.centerId());
        }
        library.removeSession(operation.centerId());
        boolean allDropped = true;
        String failure = null;
        Location dropLocation = location.clone().add(0.5d, 0.5d, 0.5d);
        for (JournalItem item : operation.items()) {
            if (!world.isChunkLoaded(location.getBlockX() >> 4, location.getBlockZ() >> 4)) {
                allDropped = false;
                failure = "Chunk unloaded while dropping music center contents";
                break;
            }
            try {
                ItemStack stack = MusicCenterItemCodec.deserialize(item.itemData());
                if (stack.getType().isAir() || stack.getAmount() <= 0) {
                    throw new IllegalArgumentException("Dropped item is empty");
                }
                Item dropped = world.dropItemNaturally(dropLocation, stack);
                if (dropped == null || !dropped.isValid() || dropped.isDead()) {
                    allDropped = false;
                    failure = "Item spawn was cancelled or invalid for item " + item.itemId();
                    logger.warning("Music center item drop was not spawned: operation=" + operation.id()
                            + " item=" + item.itemId());
                }
            } catch (RuntimeException e) {
                allDropped = false;
                failure = "Failed to drop item " + item.itemId() + ": " + e.getMessage();
                logger.log(Level.SEVERE, "Failed to drop music center item id=" + item.itemId()
                        + " operation=" + operation.id() + " center=" + operation.centerId(), e);
            }
        }
        if (allDropped) {
            runDatabase("complete destruction " + operation.id(), () -> {
                ExchangeResult completed = exchangeService.completeDestroy(operation.id());
                if (!completed.isSuccess()) {
                    logger.warning("Could not confirm music center destruction journal=" + operation.id()
                            + " status=" + completed.status() + ": " + completed.message());
                } else {
                    logger.info("Music center destroyed at " + describe(positionOf(currentLocation))
                            + ": dropped " + operation.items().size() + " item(s)");
                }
            });
        } else {
            disputeDestroyedContents(operation, failure == null
                    ? "Failed to drop one or more music center items" : failure);
        }
    }

    private void disputeDestroyedContents(JournalEntry operation, String reason) {
        runDatabase("dispute destruction " + operation.id(), () -> {
            ExchangeResult disputed = exchangeService.disputeOperation(operation.id(), reason);
            logger.warning("Music center content drop is not confirmed journal=" + operation.id()
                    + " status=" + disputed.status() + ": " + reason);
        });
    }

    private boolean runDatabase(String context, Runnable task) {
        if (!acceptingTasks || databaseExecutor.isShutdown()) {
            logger.warning("Music center database task skipped: " + context);
            return false;
        }
        try {
            databaseExecutor.execute(() -> {
                try {
                    task.run();
                } catch (RuntimeException e) {
                    logger.log(Level.SEVERE, "Music center database task failed: " + context, e);
                }
            });
            return true;
        } catch (RejectedExecutionException e) {
            logger.warning("Music center database task rejected: " + context);
            return false;
        }
    }

    private boolean runOnGameThread(Location location, String context, Runnable task) {
        try {
            regionScheduler.run(plugin, location, scheduled -> {
                try {
                    task.run();
                } catch (RuntimeException e) {
                    logger.log(Level.SEVERE, "Music center game thread task failed: " + context, e);
                }
            });
            return true;
        } catch (RuntimeException e) {
            logger.log(Level.SEVERE, "Failed to schedule music center game thread task: " + context, e);
            return false;
        }
    }

    private boolean runOnGameThreadChunk(World world, int chunkX, int chunkZ, String context, Runnable task) {
        try {
            regionScheduler.run(plugin, world, chunkX, chunkZ, scheduled -> {
                try {
                    task.run();
                } catch (RuntimeException e) {
                    logger.log(Level.SEVERE, "Music center game thread task failed: " + context, e);
                }
            });
            return true;
        } catch (RuntimeException e) {
            logger.log(Level.SEVERE, "Failed to schedule music center game thread task: " + context, e);
            return false;
        }
    }

    private long currentPositionEpoch(CenterPosition position) {
        AtomicLong epoch = positionEpochs.get(position);
        return epoch == null ? 0L : epoch.get();
    }

    private long bumpPositionEpoch(CenterPosition position) {
        return positionEpochs.computeIfAbsent(position, key -> new AtomicLong()).incrementAndGet();
    }

    private static boolean isValidItemSnapshot(byte[] data) {
        try {
            ItemStack stack = MusicCenterItemCodec.deserialize(data);
            return stack != null && !stack.getType().isAir() && stack.getAmount() > 0;
        } catch (RuntimeException e) {
            return false;
        }
    }

    private static CenterPosition positionOf(Location location) {
        World world = Objects.requireNonNull(location.getWorld(), "location world");
        return new CenterPosition(world.getUID(),
                location.getBlockX(), location.getBlockY(), location.getBlockZ());
    }

    private static String describe(CenterPosition position) {
        return position.worldId() + " " + position.x() + " " + position.y() + " " + position.z();
    }

    private static String formatLocation(Location location) {
        return Objects.requireNonNull(location.getWorld(), "location world").getName() + " "
                + location.getBlockX() + " " + location.getBlockY() + " " + location.getBlockZ();
    }

    private record PendingBreak(UUID instanceId, UUID playerId) {
    }
}
