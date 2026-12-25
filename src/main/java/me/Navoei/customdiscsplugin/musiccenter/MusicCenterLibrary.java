package me.Navoei.customdiscsplugin.musiccenter;

import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.Predicate;
import java.util.logging.Level;
import java.util.logging.Logger;

/**
 * In-memory view of music centers backed by SQLite. A failed read keeps the previous data and blocks mutations; it
 * never turns into an empty ready library.
 */
public final class MusicCenterLibrary {

    private final MusicCenterRepository repository;
    private final Logger logger;
    private final Object cacheLock = new Object();
    private final ConcurrentHashMap<CenterPosition, CenterSession> sessionsByPosition = new ConcurrentHashMap<>();
    private final ConcurrentHashMap<UUID, CenterSession> sessionsByCenterId = new ConcurrentHashMap<>();

    public MusicCenterLibrary(MusicCenterRepository repository, Logger logger) {
        this.repository = Objects.requireNonNull(repository, "repository");
        this.logger = Objects.requireNonNull(logger, "logger");
    }

    public CenterSession load(CenterPosition position) {
        Objects.requireNonNull(position, "position");
        CenterSession previous = sessionsByPosition.get(position);
        CenterSession loading = new CenterSession(position,
                previous == null ? null : previous.center(),
                previous == null ? List.of() : previous.discs(),
                CenterLoadState.LOADING,
                null);
        publish(loading);
        try {
            CenterRecord center = repository.findActiveCenterAt(position)
                    .orElseGet(() -> repository.createActiveCenter(position));
            List<DiscRecord> discs = repository.findDiscs(center.id());
            validateDiscs(center.id(), discs);
            CenterSession ready = new CenterSession(position, center, discs, CenterLoadState.READY, null);
            publish(ready);
            return ready;
        } catch (RuntimeException e) {
            logger.log(Level.SEVERE, "Failed to load music center at " + position, e);
            CenterSession failed = new CenterSession(position,
                    previous == null ? null : previous.center(),
                    previous == null ? List.of() : previous.discs(),
                    CenterLoadState.FAILED,
                    e.getMessage());
            publish(failed);
            return failed;
        }
    }

    public void beginLoading(CenterPosition position, UUID instanceId) {
        Objects.requireNonNull(position, "position");
        Objects.requireNonNull(instanceId, "instanceId");
        synchronized (cacheLock) {
            CenterSession previous = sessionsByPosition.get(position);
            if (previous != null && previous.center() != null && !previous.center().id().equals(instanceId)) {
                removeAtLocked(position);
                previous = null;
            }
            CenterSession loading = new CenterSession(position,
                    previous == null ? null : previous.center(),
                    previous == null ? List.of() : previous.discs(),
                    CenterLoadState.LOADING,
                    null);
            publishLocked(loading);
        }
    }

    public CenterSession prepareForInstance(CenterPosition position, UUID instanceId) {
        Objects.requireNonNull(position, "position");
        Objects.requireNonNull(instanceId, "instanceId");
        try {
            CenterRecord center = repository.createActiveCenter(position, instanceId);
            List<DiscRecord> discs = repository.findDiscs(center.id());
            validateDiscs(center.id(), discs);
            return new CenterSession(position, center, discs, CenterLoadState.READY, null);
        } catch (RuntimeException e) {
            logger.log(Level.SEVERE, "Failed to prepare music center instance " + instanceId
                    + " at " + position, e);
            CenterSession previous = sessionsByCenterId.get(instanceId);
            return new CenterSession(position,
                    previous == null ? null : previous.center(),
                    previous == null ? List.of() : previous.discs(),
                    CenterLoadState.FAILED,
                    e.getMessage());
        }
    }

    public CenterSession validateSession(CenterSession session, Predicate<byte[]> itemValidator) {
        Objects.requireNonNull(session, "session");
        Objects.requireNonNull(itemValidator, "itemValidator");
        if (session.state() != CenterLoadState.READY || session.center() == null) {
            return session;
        }
        for (DiscRecord disc : session.discs()) {
            boolean valid;
            try {
                valid = itemValidator.test(disc.itemData());
            } catch (RuntimeException e) {
                valid = false;
            }
            if (!valid) {
                String error = "Corrupted item snapshot for disc " + disc.id()
                        + " in center " + session.center().id();
                logger.severe(error);
                return new CenterSession(session.position(), session.center(), session.discs(),
                        CenterLoadState.FAILED, error);
            }
        }
        return session;
    }

    public void publishLoaded(CenterPosition position, UUID instanceId, CenterSession session) {
        Objects.requireNonNull(position, "position");
        Objects.requireNonNull(instanceId, "instanceId");
        Objects.requireNonNull(session, "session");
        if (!session.position().equals(position)) {
            return;
        }
        if (session.center() != null && !session.center().id().equals(instanceId)) {
            return;
        }
        synchronized (cacheLock) {
            CenterSession existing = sessionsByPosition.get(position);
            if (existing != null && existing.center() != null && !existing.center().id().equals(instanceId)) {
                return;
            }
            publishLocked(session);
        }
    }

    public CenterSession createNewCenter(CenterPosition position) {
        Objects.requireNonNull(position, "position");
        try {
            CenterRecord center = repository.createActiveCenter(position);
            CenterSession ready = new CenterSession(position, center, List.of(), CenterLoadState.READY, null);
            publish(ready);
            return ready;
        } catch (RuntimeException e) {
            logger.log(Level.SEVERE, "Failed to create music center at " + position, e);
            CenterSession failed = new CenterSession(position, null, List.of(),
                    CenterLoadState.FAILED, e.getMessage());
            publish(failed);
            return failed;
        }
    }

    public Optional<CenterSession> refresh(UUID centerId) {
        Objects.requireNonNull(centerId, "centerId");
        CenterSession previous = sessionsByCenterId.get(centerId);
        if (previous == null || !previous.isReady() || previous.center() == null) {
            return Optional.empty();
        }
        CenterPosition position = previous.position();
        try {
            CenterRecord center = repository.findCenterById(centerId).orElse(null);
            if (center == null || center.status() != CenterStatus.ACTIVE
                    || !center.position().equals(position)) {
                return Optional.empty();
            }
            List<DiscRecord> discs = repository.findDiscs(centerId);
            validateDiscs(centerId, discs);
            CenterSession ready = new CenterSession(position, center, discs, CenterLoadState.READY, null);
            synchronized (cacheLock) {
                CenterSession current = sessionsByCenterId.get(centerId);
                if (current != previous || sessionsByPosition.get(position) != previous) {
                    return Optional.ofNullable(current);
                }
                publishLocked(ready);
                return Optional.of(ready);
            }
        } catch (RuntimeException e) {
            logger.log(Level.SEVERE, "Failed to refresh music center " + centerId, e);
            CenterSession failed = new CenterSession(position, previous.center(), previous.discs(),
                    CenterLoadState.FAILED, e.getMessage());
            synchronized (cacheLock) {
                CenterSession current = sessionsByCenterId.get(centerId);
                if (current != previous || sessionsByPosition.get(position) != previous) {
                    return Optional.ofNullable(current);
                }
                publishLocked(failed);
                return Optional.of(failed);
            }
        }
    }

    public boolean isMutable(UUID centerId) {
        if (centerId == null) {
            return false;
        }
        CenterSession session = sessionsByCenterId.get(centerId);
        return session != null && session.isMutable();
    }

    public Optional<CenterSession> findByPosition(CenterPosition position) {
        return Optional.ofNullable(sessionsByPosition.get(position));
    }

    public Optional<CenterSession> findById(UUID centerId) {
        return Optional.ofNullable(sessionsByCenterId.get(centerId));
    }

    public List<CenterSession> sessionsInChunk(UUID worldId, int chunkX, int chunkZ) {
        List<CenterSession> result = new ArrayList<>();
        for (CenterSession session : sessionsByPosition.values()) {
            CenterPosition position = session.position();
            if (position.worldId().equals(worldId)
                    && position.chunkX() == chunkX
                    && position.chunkZ() == chunkZ) {
                result.add(session);
            }
        }
        return result;
    }

    public List<CenterSession> allSessions() {
        return List.copyOf(sessionsByPosition.values());
    }

    public void removeSession(UUID centerId) {
        if (centerId == null) {
            return;
        }
        synchronized (cacheLock) {
            CenterSession removed = sessionsByCenterId.remove(centerId);
            if (removed != null) {
                sessionsByPosition.remove(removed.position(), removed);
            }
        }
    }

    public void removeAt(CenterPosition position) {
        if (position == null) {
            return;
        }
        synchronized (cacheLock) {
            removeAtLocked(position);
        }
    }

    private void removeAtLocked(CenterPosition position) {
        CenterSession removed = sessionsByPosition.remove(position);
        if (removed != null && removed.center() != null) {
            sessionsByCenterId.remove(removed.center().id(), removed);
        }
    }

    public void clear() {
        synchronized (cacheLock) {
            sessionsByPosition.clear();
            sessionsByCenterId.clear();
        }
    }

    private void publish(CenterSession session) {
        synchronized (cacheLock) {
            publishLocked(session);
        }
    }

    private void publishLocked(CenterSession session) {
        CenterSession previousAtPosition = sessionsByPosition.put(session.position(), session);
        if (previousAtPosition != null && previousAtPosition.center() != null
                && (session.center() == null || !previousAtPosition.center().id().equals(session.center().id()))) {
            sessionsByCenterId.remove(previousAtPosition.center().id(), previousAtPosition);
        }
        if (session.center() != null) {
            CenterSession previousById = sessionsByCenterId.put(session.center().id(), session);
            if (previousById != null && !previousById.position().equals(session.position())) {
                sessionsByPosition.remove(previousById.position(), previousById);
            }
        }
    }

    private static void validateDiscs(UUID centerId, List<DiscRecord> discs) {
        boolean[] usedSlots = new boolean[MusicCenterRepository.SLOT_COUNT];
        for (DiscRecord disc : discs) {
            if (!disc.centerId().equals(centerId)) {
                throw new MusicCenterStorageException("Corrupted disc " + disc.id()
                        + " belongs to another center: " + disc.centerId());
            }
            if (disc.slot() < 0 || disc.slot() >= MusicCenterRepository.SLOT_COUNT || usedSlots[disc.slot()]) {
                throw new MusicCenterStorageException("Corrupted disc slot " + disc.slot()
                        + " in center " + centerId);
            }
            usedSlots[disc.slot()] = true;
            if (disc.itemData().length == 0) {
                throw new MusicCenterStorageException("Corrupted empty item data for disc "
                        + disc.id() + " in center " + centerId);
            }
        }
    }
}
