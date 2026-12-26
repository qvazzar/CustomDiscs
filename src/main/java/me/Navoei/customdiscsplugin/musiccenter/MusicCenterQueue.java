package me.Navoei.customdiscsplugin.musiccenter;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.Deque;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Random;
import java.util.Set;
import java.util.UUID;

/**
 * Playback queue of a music center. Contains no Bukkit types and tracks discs by their id.
 * <p>
 * The initial order is read from the non-empty slots left to right, top to bottom, which is the ascending slot
 * order. Reordering only changes the order for the next transition; the current disc keeps playing.
 * <p>
 * Manual previous and next transitions cycle through occupied slots regardless of the repeat mode. In shuffle mode,
 * previous moves back through history, next first replays the traversed history forward and then picks random discs
 * without repeats, starting a new cycle manually even when repeat is off. The natural end of a disc keeps the regular
 * {@link RepeatMode} rules: {@link RepeatMode#ONE} repeats only on a natural end, while off and queue modes follow
 * the remaining shuffle cycle or the slot order.
 */
public final class MusicCenterQueue {

    public static final int MAX_HISTORY_SIZE = 64;

    private record Entry(UUID id, int slot) {
    }

    private final List<Entry> entries = new ArrayList<>();
    private final Deque<UUID> history = new ArrayDeque<>();
    private final Deque<UUID> forwardHistory = new ArrayDeque<>();
    private final List<UUID> shuffleRemaining = new ArrayList<>();
    private final Set<UUID> failedInPass = new LinkedHashSet<>();
    private final Random random;
    private RepeatMode repeatMode;
    private boolean shuffle;
    private UUID currentId;

    public MusicCenterQueue(List<DiscRecord> discs, RepeatMode repeatMode, boolean shuffle, Random random) {
        Objects.requireNonNull(discs, "discs");
        this.repeatMode = Objects.requireNonNull(repeatMode, "repeatMode");
        this.shuffle = shuffle;
        this.random = Objects.requireNonNull(random, "random");
        entries.addAll(sortedEntries(discs));
        if (shuffle) {
            shuffleRemaining.addAll(orderedIds());
        }
    }

    public MusicCenterQueue(List<DiscRecord> discs, RepeatMode repeatMode, boolean shuffle) {
        this(discs, repeatMode, shuffle, new Random());
    }

    /**
     * Adds a disc into the slot order and into the remaining shuffle cycle.
     *
     * @throws IllegalArgumentException if the id or slot is already used
     */
    public void addDisc(DiscRecord disc) {
        Objects.requireNonNull(disc, "disc");
        if (contains(disc.id())) {
            throw new IllegalArgumentException("Duplicate disc id: " + disc.id());
        }
        for (Entry entry : entries) {
            if (entry.slot() == disc.slot()) {
                throw new IllegalArgumentException("Duplicate disc slot: " + disc.slot());
            }
        }
        int index = 0;
        while (index < entries.size() && entries.get(index).slot() < disc.slot()) {
            index++;
        }
        entries.add(index, new Entry(disc.id(), disc.slot()));
        if (shuffle && !disc.id().equals(currentId)) {
            shuffleRemaining.add(disc.id());
        }
    }

    /**
     * Removes a disc. If the removed disc is current, the next disc at its former place becomes current.
     *
     * @return true if the disc was present
     */
    public boolean removeDisc(UUID discId) {
        Objects.requireNonNull(discId, "discId");
        int index = -1;
        for (int i = 0; i < entries.size(); i++) {
            if (entries.get(i).id().equals(discId)) {
                index = i;
                break;
            }
        }
        if (index < 0) {
            return false;
        }
        boolean wasCurrent = discId.equals(currentId);
        entries.remove(index);
        shuffleRemaining.remove(discId);
        failedInPass.remove(discId);
        if (!wasCurrent) {
            return true;
        }
        failedInPass.clear();
        forwardHistory.clear();
        currentId = null;
        if (entries.isEmpty()) {
            return true;
        }
        if (shuffle) {
            currentId = nextShuffleAfterRemoval();
        } else if (index < entries.size()) {
            currentId = entries.get(index).id();
        } else if (repeatMode != RepeatMode.OFF) {
            currentId = entries.getFirst().id();
        }
        return true;
    }

    /**
     * Updates the stored slots of existing entries from a fresh snapshot without changing the queue order, current
     * disc, history or shuffle cycle. Removed discs are ignored; every existing entry must be present in the snapshot.
     *
     * @throws IllegalArgumentException if an existing entry is missing from the snapshot
     */
    public void rebindSlots(List<DiscRecord> discs) {
        Objects.requireNonNull(discs, "discs");
        Map<UUID, Integer> slotById = new HashMap<>();
        for (DiscRecord disc : discs) {
            if (slotById.put(disc.id(), disc.slot()) != null) {
                throw new IllegalArgumentException("Duplicate disc id in snapshot: " + disc.id());
            }
        }
        for (int i = 0; i < entries.size(); i++) {
            Entry entry = entries.get(i);
            Integer slot = slotById.get(entry.id());
            if (slot == null) {
                throw new IllegalArgumentException("Disc missing from snapshot during slot rebind: " + entry.id());
            }
            entries.set(i, new Entry(entry.id(), slot));
        }
    }

    /**
     * Reorders the queue by the slots of the given discs. The disc set must stay the same.
     * The current disc is kept by its id and is not restarted.
     */
    public void reorder(List<DiscRecord> discs) {
        Objects.requireNonNull(discs, "discs");
        List<Entry> reordered = sortedEntries(discs);
        if (reordered.size() != entries.size()) {
            throw new IllegalArgumentException("Disc set changed during reorder");
        }
        Set<UUID> remainingIds = new HashSet<>();
        for (Entry entry : entries) {
            remainingIds.add(entry.id());
        }
        for (Entry entry : reordered) {
            if (!remainingIds.remove(entry.id())) {
                throw new IllegalArgumentException("Disc set changed during reorder: " + entry.id());
            }
        }
        if (!remainingIds.isEmpty()) {
            throw new IllegalArgumentException("Disc set changed during reorder");
        }
        entries.clear();
        entries.addAll(reordered);
    }

    /**
     * Selects a disc directly. The caller starts this disc from the beginning.
     *
     * @return the selected id, or empty if the disc is not in the queue
     */
    public Optional<UUID> select(UUID discId) {
        Objects.requireNonNull(discId, "discId");
        if (!contains(discId)) {
            return Optional.empty();
        }
        if (currentId != null && !currentId.equals(discId)) {
            pushHistory(currentId);
        }
        currentId = discId;
        shuffleRemaining.remove(discId);
        forwardHistory.clear();
        failedInPass.clear();
        return Optional.of(discId);
    }

    /**
     * Starts playback from the beginning of the queue or from a new shuffle cycle.
     *
     * @return the started disc, or empty if the queue is empty
     */
    public Optional<UUID> start() {
        if (entries.isEmpty()) {
            return Optional.empty();
        }
        UUID previous = currentId;
        UUID next;
        if (shuffle) {
            shuffleRemaining.clear();
            shuffleRemaining.addAll(orderedIds());
            next = shuffleRemaining.remove(random.nextInt(shuffleRemaining.size()));
        } else {
            next = entries.getFirst().id();
        }
        if (previous != null && !previous.equals(next)) {
            pushHistory(previous);
        }
        currentId = next;
        forwardHistory.clear();
        failedInPass.clear();
        return Optional.of(next);
    }

    /**
     * Handles the natural end of the current disc.
     *
     * @return the next current disc, or empty when playback stops
     */
    public Optional<UUID> finishCurrent() {
        if (currentId == null) {
            return Optional.empty();
        }
        if (repeatMode == RepeatMode.ONE) {
            failedInPass.clear();
            return Optional.of(currentId);
        }
        return advanceNatural();
    }

    /**
     * Handles a manual next transition. Cycles through occupied slots regardless of the repeat mode; in shuffle mode
     * replays traversed history first and then starts a new shuffle cycle when the current cycle is exhausted.
     *
     * @return the next current disc, or empty when the queue has no current disc
     */
    public Optional<UUID> skipToNext() {
        if (currentId == null) {
            return Optional.empty();
        }
        failedInPass.clear();
        UUID next = shuffle ? nextShuffleManual() : nextLinearManual();
        if (next == null) {
            return Optional.empty();
        }
        if (!next.equals(currentId)) {
            pushHistory(currentId);
        }
        currentId = next;
        shuffleRemaining.remove(next);
        return Optional.of(next);
    }

    /**
     * Handles a failure of the current disc. Iterates over the queue at most one pass even with repeat enabled.
     *
     * @return the next current disc to try, or empty when no playable candidate remains
     */
    public Optional<UUID> trackFailed() {
        if (currentId == null) {
            return Optional.empty();
        }
        failedInPass.add(currentId);
        shuffleRemaining.remove(currentId);
        forwardHistory.clear();
        if (failedInPass.size() >= entries.size()) {
            currentId = null;
            failedInPass.clear();
            return Optional.empty();
        }
        UUID next = shuffle ? nextShuffleAfterFailure() : nextLinearAfterFailure();
        if (next == null) {
            currentId = null;
            failedInPass.clear();
            return Optional.empty();
        }
        currentId = next;
        shuffleRemaining.remove(next);
        return Optional.of(next);
    }

    /**
     * Goes back to the previous disc, skipping discs that were removed from the queue. In shuffle mode this walks
     * back through the playback history first; in slot order it cycles through occupied slots regardless of repeat.
     *
     * @return the previous disc, or empty when the queue is empty
     */
    public Optional<UUID> previous() {
        if (entries.isEmpty()) {
            return Optional.empty();
        }
        UUID previous = currentId;
        UUID candidate = shuffle ? previousShuffle() : previousLinear();
        if (candidate == null) {
            return Optional.empty();
        }
        if (shuffle && previous != null && !previous.equals(candidate)) {
            pushForward(previous);
        }
        currentId = candidate;
        shuffleRemaining.remove(candidate);
        failedInPass.clear();
        return Optional.of(candidate);
    }

    public void setRepeatMode(RepeatMode repeatMode) {
        this.repeatMode = Objects.requireNonNull(repeatMode, "repeatMode");
    }

    public RepeatMode repeatMode() {
        return repeatMode;
    }

    /**
     * Enables or disables shuffle without restarting the current disc.
     */
    public void setShuffle(boolean shuffle) {
        if (this.shuffle == shuffle) {
            return;
        }
        this.shuffle = shuffle;
        shuffleRemaining.clear();
        forwardHistory.clear();
        if (shuffle) {
            for (Entry entry : entries) {
                if (currentId == null || !entry.id().equals(currentId)) {
                    shuffleRemaining.add(entry.id());
                }
            }
            if (shuffleRemaining.isEmpty() && currentId != null && contains(currentId)) {
                shuffleRemaining.add(currentId);
            }
        }
        failedInPass.clear();
    }

    public boolean isShuffle() {
        return shuffle;
    }

    public Optional<UUID> current() {
        return Optional.ofNullable(currentId);
    }

    /**
     * @return copy of the disc ids in slot order
     */
    public List<UUID> orderedIds() {
        List<UUID> ids = new ArrayList<>(entries.size());
        for (Entry entry : entries) {
            ids.add(entry.id());
        }
        return List.copyOf(ids);
    }

    /**
     * @return copy of the history from oldest to newest
     */
    public List<UUID> history() {
        return List.copyOf(history);
    }

    public int size() {
        return entries.size();
    }

    public boolean isEmpty() {
        return entries.isEmpty();
    }

    private Optional<UUID> advanceNatural() {
        failedInPass.clear();
        UUID next = shuffle ? nextShuffleNatural() : nextLinearNatural();
        if (next == null) {
            pushHistory(currentId);
            currentId = null;
            forwardHistory.clear();
            return Optional.empty();
        }
        if (!next.equals(currentId)) {
            pushHistory(currentId);
        }
        currentId = next;
        shuffleRemaining.remove(next);
        forwardHistory.clear();
        return Optional.of(next);
    }

    private UUID nextLinearNatural() {
        int currentIndex = indexOf(currentId);
        if (currentIndex < 0) {
            return null;
        }
        if (currentIndex + 1 < entries.size()) {
            return entries.get(currentIndex + 1).id();
        }
        if (repeatMode == RepeatMode.OFF) {
            return null;
        }
        return entries.getFirst().id();
    }

    private UUID nextLinearManual() {
        int currentIndex = indexOf(currentId);
        if (currentIndex < 0) {
            return null;
        }
        return entries.get((currentIndex + 1) % entries.size()).id();
    }

    private UUID previousLinear() {
        int currentIndex = indexOf(currentId);
        if (currentIndex < 0) {
            return entries.getLast().id();
        }
        return entries.get((currentIndex - 1 + entries.size()) % entries.size()).id();
    }

    private UUID previousShuffle() {
        while (!history.isEmpty()) {
            UUID candidate = history.removeLast();
            if (candidate.equals(currentId) || !contains(candidate)) {
                continue;
            }
            return candidate;
        }
        return previousLinear();
    }

    private UUID nextShuffleNatural() {
        while (!shuffleRemaining.isEmpty()) {
            UUID candidate = shuffleRemaining.remove(random.nextInt(shuffleRemaining.size()));
            if (!candidate.equals(currentId) && contains(candidate)) {
                return candidate;
            }
        }
        if (repeatMode == RepeatMode.OFF) {
            return null;
        }
        return pickNewShuffleCycle();
    }

    private UUID nextShuffleManual() {
        while (!forwardHistory.isEmpty()) {
            UUID candidate = forwardHistory.removeFirst();
            if (!candidate.equals(currentId) && contains(candidate)) {
                return candidate;
            }
        }
        while (!shuffleRemaining.isEmpty()) {
            UUID candidate = shuffleRemaining.remove(random.nextInt(shuffleRemaining.size()));
            if (!candidate.equals(currentId) && contains(candidate)) {
                return candidate;
            }
        }
        return pickNewShuffleCycle();
    }

    private UUID pickNewShuffleCycle() {
        List<UUID> candidates = new ArrayList<>();
        for (Entry entry : entries) {
            UUID id = entry.id();
            if (!id.equals(currentId)) {
                candidates.add(id);
            }
        }
        if (candidates.isEmpty() && currentId != null && contains(currentId)) {
            candidates.add(currentId);
        }
        if (candidates.isEmpty()) {
            return null;
        }
        UUID picked = candidates.get(random.nextInt(candidates.size()));
        shuffleRemaining.clear();
        for (Entry entry : entries) {
            if (!entry.id().equals(picked)) {
                shuffleRemaining.add(entry.id());
            }
        }
        return picked;
    }

    private UUID nextShuffleAfterRemoval() {
        while (!shuffleRemaining.isEmpty()) {
            UUID candidate = shuffleRemaining.remove(random.nextInt(shuffleRemaining.size()));
            if (contains(candidate)) {
                return candidate;
            }
        }
        if (repeatMode == RepeatMode.OFF) {
            return null;
        }
        List<Entry> candidates = new ArrayList<>(entries);
        if (candidates.isEmpty()) {
            return null;
        }
        UUID picked = candidates.get(random.nextInt(candidates.size())).id();
        shuffleRemaining.clear();
        for (Entry entry : entries) {
            if (!entry.id().equals(picked)) {
                shuffleRemaining.add(entry.id());
            }
        }
        return picked;
    }

    private UUID nextLinearAfterFailure() {
        int currentIndex = indexOf(currentId);
        if (currentIndex < 0) {
            return null;
        }
        for (int i = currentIndex + 1; i < entries.size(); i++) {
            UUID id = entries.get(i).id();
            if (!failedInPass.contains(id)) {
                return id;
            }
        }
        if (repeatMode != RepeatMode.OFF) {
            for (int i = 0; i < currentIndex; i++) {
                UUID id = entries.get(i).id();
                if (!failedInPass.contains(id)) {
                    return id;
                }
            }
        }
        return null;
    }

    private UUID nextShuffleAfterFailure() {
        for (int i = shuffleRemaining.size() - 1; i >= 0; i--) {
            if (failedInPass.contains(shuffleRemaining.get(i))) {
                shuffleRemaining.remove(i);
            }
        }
        if (!shuffleRemaining.isEmpty()) {
            return shuffleRemaining.remove(random.nextInt(shuffleRemaining.size()));
        }
        if (repeatMode == RepeatMode.OFF) {
            return null;
        }
        List<UUID> candidates = new ArrayList<>();
        for (Entry entry : entries) {
            UUID id = entry.id();
            if (!failedInPass.contains(id) && !id.equals(currentId)) {
                candidates.add(id);
            }
        }
        if (candidates.isEmpty()) {
            for (Entry entry : entries) {
                UUID id = entry.id();
                if (!failedInPass.contains(id)) {
                    candidates.add(id);
                }
            }
        }
        if (candidates.isEmpty()) {
            return null;
        }
        UUID picked = candidates.get(random.nextInt(candidates.size()));
        for (Entry entry : entries) {
            UUID id = entry.id();
            if (!id.equals(picked) && !failedInPass.contains(id)) {
                shuffleRemaining.add(id);
            }
        }
        return picked;
    }

    private void pushHistory(UUID discId) {
        if (discId == null) {
            return;
        }
        if (!history.isEmpty() && history.peekLast().equals(discId)) {
            return;
        }
        history.addLast(discId);
        while (history.size() > MAX_HISTORY_SIZE) {
            history.removeFirst();
        }
    }

    private void pushForward(UUID discId) {
        if (discId == null) {
            return;
        }
        if (!forwardHistory.isEmpty() && forwardHistory.peekFirst().equals(discId)) {
            return;
        }
        forwardHistory.addFirst(discId);
        while (forwardHistory.size() > MAX_HISTORY_SIZE) {
            forwardHistory.removeLast();
        }
    }

    private boolean contains(UUID discId) {
        return indexOf(discId) >= 0;
    }

    private int indexOf(UUID discId) {
        if (discId == null) {
            return -1;
        }
        for (int i = 0; i < entries.size(); i++) {
            if (entries.get(i).id().equals(discId)) {
                return i;
            }
        }
        return -1;
    }

    private static List<Entry> sortedEntries(List<DiscRecord> discs) {
        List<Entry> result = new ArrayList<>(discs.size());
        Set<UUID> ids = new HashSet<>();
        Set<Integer> slots = new HashSet<>();
        for (DiscRecord disc : discs) {
            Objects.requireNonNull(disc, "disc");
            if (!ids.add(disc.id())) {
                throw new IllegalArgumentException("Duplicate disc id: " + disc.id());
            }
            if (!slots.add(disc.slot())) {
                throw new IllegalArgumentException("Duplicate disc slot: " + disc.slot());
            }
            result.add(new Entry(disc.id(), disc.slot()));
        }
        result.sort(Comparator.comparingInt(Entry::slot));
        return result;
    }
}
