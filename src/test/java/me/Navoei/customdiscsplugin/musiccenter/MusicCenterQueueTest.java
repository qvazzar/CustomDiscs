package me.Navoei.customdiscsplugin.musiccenter;

import org.junit.jupiter.api.Test;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Optional;
import java.util.Random;
import java.util.Set;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class MusicCenterQueueTest {

    private static final UUID CENTER_ID = UUID.fromString("00000000-0000-0000-0000-000000000001");

    private static UUID id(int value) {
        return new UUID(0L, value);
    }

    private static DiscRecord disc(UUID id, int slot, String song) {
        return new DiscRecord(id, CENTER_ID, slot, song.getBytes(StandardCharsets.UTF_8), 0L, 0L);
    }

    private static List<DiscRecord> threeDiscs() {
        return List.of(
                disc(id(1), 0, "a"),
                disc(id(2), 9, "b"),
                disc(id(3), 17, "c"));
    }

    @Test
    void constructor_readsSlotsAscendingAndCopiesInput() {
        DiscRecord first = disc(id(1), 35, "a");
        DiscRecord second = disc(id(2), 0, "b");
        DiscRecord third = disc(id(3), 9, "c");
        List<DiscRecord> input = new ArrayList<>(List.of(first, second, third));

        MusicCenterQueue queue = new MusicCenterQueue(input, RepeatMode.OFF, false, new Random(1));
        input.clear();

        assertEquals(List.of(id(2), id(3), id(1)), queue.orderedIds());
        assertEquals(3, queue.size());
        assertFalse(queue.isEmpty());
        assertThrows(UnsupportedOperationException.class, () -> queue.orderedIds().add(id(4)));
    }

    @Test
    void constructor_duplicateIdOrSlot_rejected() {
        DiscRecord first = disc(id(1), 0, "a");
        DiscRecord sameId = disc(id(1), 1, "b");
        DiscRecord sameSlot = disc(id(2), 0, "c");

        assertThrows(IllegalArgumentException.class,
                () -> new MusicCenterQueue(List.of(first, sameId), RepeatMode.OFF, false, new Random(1)));
        assertThrows(IllegalArgumentException.class,
                () -> new MusicCenterQueue(List.of(first, sameSlot), RepeatMode.OFF, false, new Random(1)));
    }

    @Test
    void emptyQueue_allOperationsReturnEmptyUntilDiscAdded() {
        MusicCenterQueue queue = new MusicCenterQueue(List.of(), RepeatMode.QUEUE, true, new Random(1));

        assertTrue(queue.isEmpty());
        assertEquals(0, queue.size());
        assertTrue(queue.current().isEmpty());
        assertTrue(queue.start().isEmpty());
        assertTrue(queue.finishCurrent().isEmpty());
        assertTrue(queue.skipToNext().isEmpty());
        assertTrue(queue.previous().isEmpty());
        assertTrue(queue.trackFailed().isEmpty());
        assertFalse(queue.removeDisc(id(1)));
        assertTrue(queue.orderedIds().isEmpty());
        assertTrue(queue.history().isEmpty());

        queue.setShuffle(false);
        queue.setShuffle(true);
        queue.setRepeatMode(RepeatMode.ONE);
        queue.reorder(List.of());
        assertTrue(queue.start().isEmpty());

        queue.setShuffle(false);
        queue.setRepeatMode(RepeatMode.OFF);
        queue.addDisc(disc(id(1), 0, "a"));
        assertEquals(Optional.of(id(1)), queue.start());
        assertEquals(Optional.of(id(1)), queue.current());
    }

    @Test
    void singleDisc_allRepeatModesAndShuffle() {
        for (RepeatMode mode : RepeatMode.values()) {
            for (boolean shuffle : new boolean[]{false, true}) {
                MusicCenterQueue queue = new MusicCenterQueue(
                        List.of(disc(id(1), 0, "a")), mode, shuffle, new Random(1));

                assertEquals(Optional.of(id(1)), queue.start());
                Optional<UUID> natural = queue.finishCurrent();
                if (mode == RepeatMode.OFF) {
                    assertTrue(natural.isEmpty());
                    assertTrue(queue.current().isEmpty());
                    assertEquals(Optional.of(id(1)), queue.start());
                } else {
                    assertEquals(Optional.of(id(1)), natural);
                    assertEquals(Optional.of(id(1)), queue.current());
                }

                assertEquals(Optional.of(id(1)), queue.skipToNext());
                assertEquals(Optional.of(id(1)), queue.previous());
            }
        }
    }

    @Test
    void repeatOff_linear_playsInOrderAndStops() {
        MusicCenterQueue queue = new MusicCenterQueue(threeDiscs(), RepeatMode.OFF, false, new Random(1));

        assertEquals(Optional.of(id(1)), queue.start());
        assertEquals(Optional.of(id(2)), queue.finishCurrent());
        assertEquals(Optional.of(id(3)), queue.finishCurrent());
        assertTrue(queue.finishCurrent().isEmpty());
        assertTrue(queue.current().isEmpty());
        assertEquals(List.of(id(1), id(2), id(3)), queue.history());
    }

    @Test
    void repeatOff_shuffle_playsEachDiscOnceAndStops() {
        MusicCenterQueue queue = new MusicCenterQueue(threeDiscs(), RepeatMode.OFF, true, new Random(7));

        Set<UUID> played = new LinkedHashSet<>();
        played.add(queue.start().orElseThrow());
        while (true) {
            Optional<UUID> next = queue.finishCurrent();
            if (next.isEmpty()) {
                break;
            }
            assertTrue(played.add(next.get()));
        }

        assertEquals(Set.of(id(1), id(2), id(3)), played);
        assertTrue(queue.current().isEmpty());
    }

    @Test
    void repeatQueue_linear_wrapsToFirst() {
        MusicCenterQueue queue = new MusicCenterQueue(threeDiscs(), RepeatMode.QUEUE, false, new Random(1));

        assertEquals(Optional.of(id(1)), queue.start());
        assertEquals(Optional.of(id(2)), queue.finishCurrent());
        assertEquals(Optional.of(id(3)), queue.finishCurrent());
        assertEquals(Optional.of(id(1)), queue.finishCurrent());
        assertEquals(Optional.of(id(2)), queue.finishCurrent());
    }

    @Test
    void repeatQueue_shuffle_formsNewCyclesWithoutImmediateRepeatAndIsReproducible() {
        List<DiscRecord> discs = threeDiscs();
        MusicCenterQueue queue = new MusicCenterQueue(discs, RepeatMode.QUEUE, true, new Random(42));
        MusicCenterQueue sameSeed = new MusicCenterQueue(discs, RepeatMode.QUEUE, true, new Random(42));

        List<UUID> sequence = playSequence(queue, 12);
        List<UUID> repeated = playSequence(sameSeed, 12);

        assertEquals(sequence, repeated);
        for (int cycle = 0; cycle < 4; cycle++) {
            List<UUID> cycleIds = sequence.subList(cycle * 3, cycle * 3 + 3);
            assertEquals(3, new HashSet<>(cycleIds).size());
            assertEquals(Set.of(id(1), id(2), id(3)), new HashSet<>(cycleIds));
            if (cycle > 0) {
                assertNotEquals(sequence.get(cycle * 3 - 1), sequence.get(cycle * 3));
            }
        }
    }

    @Test
    void repeatOne_linear_repeatsOnlyOnNaturalEndAndManualSkipStillAdvances() {
        MusicCenterQueue queue = new MusicCenterQueue(threeDiscs(), RepeatMode.ONE, false, new Random(1));

        assertEquals(Optional.of(id(1)), queue.start());
        assertEquals(Optional.of(id(1)), queue.finishCurrent());
        assertEquals(Optional.of(id(1)), queue.finishCurrent());
        assertEquals(Optional.of(id(2)), queue.skipToNext());
        assertEquals(Optional.of(id(2)), queue.finishCurrent());
        assertEquals(Optional.of(id(3)), queue.skipToNext());
        assertEquals(Optional.of(id(3)), queue.finishCurrent());
        assertEquals(Optional.of(id(1)), queue.skipToNext());
    }

    @Test
    void repeatOne_shuffle_keepsCycleRemainderUntilDiscChanges() {
        MusicCenterQueue queue = new MusicCenterQueue(threeDiscs(), RepeatMode.ONE, true, new Random(9));

        UUID first = queue.start().orElseThrow();
        assertEquals(Optional.of(first), queue.finishCurrent());
        assertEquals(Optional.of(first), queue.finishCurrent());

        UUID second = queue.skipToNext().orElseThrow();
        assertNotEquals(first, second);
        assertEquals(Optional.of(second), queue.finishCurrent());
        assertEquals(Optional.of(second), queue.finishCurrent());

        UUID third = queue.skipToNext().orElseThrow();
        assertNotEquals(first, third);
        assertNotEquals(second, third);
        assertEquals(Set.of(id(1), id(2), id(3)), Set.of(first, second, third));
        assertEquals(Optional.of(third), queue.finishCurrent());

        UUID nextCycle = queue.skipToNext().orElseThrow();
        assertNotEquals(third, nextCycle);
    }

    @Test
    void shuffle_addedDiscJoinsRemainingCycle() {
        List<DiscRecord> discs = new ArrayList<>(List.of(disc(id(1), 0, "a"), disc(id(2), 1, "b")));
        MusicCenterQueue queue = new MusicCenterQueue(discs, RepeatMode.OFF, true, new Random(3));

        Set<UUID> played = new LinkedHashSet<>();
        played.add(queue.start().orElseThrow());
        queue.addDisc(disc(id(3), 2, "c"));
        while (true) {
            Optional<UUID> next = queue.finishCurrent();
            if (next.isEmpty()) {
                break;
            }
            assertTrue(played.add(next.get()));
        }

        assertEquals(Set.of(id(1), id(2), id(3)), played);
    }

    @Test
    void shuffle_removedDiscIsExcludedFromCycle() {
        MusicCenterQueue queue = new MusicCenterQueue(threeDiscs(), RepeatMode.OFF, true, new Random(5));

        Set<UUID> played = new LinkedHashSet<>();
        UUID first = queue.start().orElseThrow();
        played.add(first);
        UUID removed = queue.orderedIds().stream()
                .filter(discId -> !discId.equals(first))
                .findFirst()
                .orElseThrow();
        assertTrue(queue.removeDisc(removed));
        while (true) {
            Optional<UUID> next = queue.finishCurrent();
            if (next.isEmpty()) {
                break;
            }
            assertTrue(played.add(next.get()));
        }

        assertEquals(2, played.size());
        assertFalse(played.contains(removed));
    }

    @Test
    void duplicateSongCopies_areTrackedByDistinctIds() {
        DiscRecord first = disc(id(1), 0, "same-song");
        DiscRecord second = disc(id(2), 5, "same-song");
        MusicCenterQueue queue = new MusicCenterQueue(List.of(second, first), RepeatMode.OFF, false, new Random(1));

        assertEquals(List.of(id(1), id(2)), queue.orderedIds());
        assertEquals(Optional.of(id(1)), queue.start());
        assertEquals(Optional.of(id(2)), queue.finishCurrent());
        assertTrue(queue.finishCurrent().isEmpty());
        assertTrue(queue.removeDisc(id(1)));
        assertEquals(List.of(id(2)), queue.orderedIds());
        assertEquals(Optional.of(id(2)), queue.start());
    }

    @Test
    void reorder_keepsCurrentAndUsesNewOrderForNextTransition() {
        DiscRecord a = disc(id(1), 0, "a");
        DiscRecord b = disc(id(2), 1, "b");
        DiscRecord c = disc(id(3), 2, "c");
        MusicCenterQueue queue = new MusicCenterQueue(List.of(a, b, c), RepeatMode.QUEUE, false, new Random(1));
        assertEquals(Optional.of(id(1)), queue.start());

        queue.reorder(List.of(
                disc(id(2), 0, "b"),
                disc(id(1), 1, "a"),
                disc(id(3), 2, "c")));

        assertEquals(Optional.of(id(1)), queue.current());
        assertEquals(List.of(id(2), id(1), id(3)), queue.orderedIds());
        assertEquals(Optional.of(id(3)), queue.skipToNext());
    }

    @Test
    void reorder_shuffleKeepsCurrentPlaying() {
        MusicCenterQueue queue = new MusicCenterQueue(threeDiscs(), RepeatMode.QUEUE, true, new Random(11));
        UUID current = queue.start().orElseThrow();

        queue.reorder(List.of(
                disc(id(3), 0, "c"),
                disc(id(2), 1, "b"),
                disc(id(1), 2, "a")));

        assertEquals(Optional.of(current), queue.current());
        assertEquals(List.of(id(3), id(2), id(1)), queue.orderedIds());
    }

    @Test
    void reorder_changedSet_rejected() {
        MusicCenterQueue queue = new MusicCenterQueue(threeDiscs(), RepeatMode.OFF, false, new Random(1));

        assertThrows(IllegalArgumentException.class,
                () -> queue.reorder(List.of(disc(id(1), 0, "a"), disc(id(2), 1, "b"))));
        assertThrows(IllegalArgumentException.class,
                () -> queue.reorder(List.of(
                        disc(id(1), 0, "a"),
                        disc(id(2), 1, "b"),
                        disc(id(4), 2, "d"))));
        assertThrows(IllegalArgumentException.class,
                () -> queue.reorder(List.of(
                        disc(id(1), 0, "a"),
                        disc(id(2), 1, "b"),
                        disc(id(3), 1, "c"))));
    }

    @Test
    void removeCurrent_middle_advancesToNextAtFormerSlot() {
        MusicCenterQueue queue = new MusicCenterQueue(threeDiscs(), RepeatMode.QUEUE, false, new Random(1));
        assertEquals(Optional.of(id(1)), queue.start());
        assertEquals(Optional.of(id(2)), queue.skipToNext());

        assertTrue(queue.removeDisc(id(2)));

        assertEquals(Optional.of(id(3)), queue.current());
        assertEquals(List.of(id(1), id(3)), queue.orderedIds());
    }

    @Test
    void removeCurrent_last_respectsRepeatMode() {
        MusicCenterQueue off = new MusicCenterQueue(threeDiscs(), RepeatMode.OFF, false, new Random(1));
        off.select(id(3));
        assertTrue(off.removeDisc(id(3)));
        assertTrue(off.current().isEmpty());

        MusicCenterQueue repeatQueue = new MusicCenterQueue(threeDiscs(), RepeatMode.QUEUE, false, new Random(1));
        repeatQueue.select(id(3));
        assertTrue(repeatQueue.removeDisc(id(3)));
        assertEquals(Optional.of(id(1)), repeatQueue.current());

        MusicCenterQueue repeatOne = new MusicCenterQueue(threeDiscs(), RepeatMode.ONE, false, new Random(1));
        repeatOne.select(id(3));
        assertTrue(repeatOne.removeDisc(id(3)));
        assertEquals(Optional.of(id(1)), repeatOne.current());
    }

    @Test
    void removeCurrent_offSingle_stops() {
        MusicCenterQueue queue = new MusicCenterQueue(
                List.of(disc(id(1), 0, "a")), RepeatMode.OFF, false, new Random(1));
        queue.start();
        assertTrue(queue.removeDisc(id(1)));
        assertTrue(queue.current().isEmpty());
        assertTrue(queue.start().isEmpty());
    }

    @Test
    void removeCurrent_shuffle_continuesRemainingCycle() {
        MusicCenterQueue queue = new MusicCenterQueue(threeDiscs(), RepeatMode.OFF, true, new Random(11));
        UUID first = queue.start().orElseThrow();

        assertTrue(queue.removeDisc(first));

        UUID second = queue.current().orElseThrow();
        assertNotEquals(first, second);
        Set<UUID> played = new LinkedHashSet<>();
        played.add(second);
        while (true) {
            Optional<UUID> next = queue.finishCurrent();
            if (next.isEmpty()) {
                break;
            }
            assertTrue(played.add(next.get()));
        }
        assertEquals(2, played.size());
        assertFalse(played.contains(first));
    }

    @Test
    void removeNonCurrent_keepsCurrentPlaying() {
        MusicCenterQueue queue = new MusicCenterQueue(threeDiscs(), RepeatMode.QUEUE, false, new Random(1));
        queue.start();
        queue.skipToNext();

        assertTrue(queue.removeDisc(id(1)));

        assertEquals(Optional.of(id(2)), queue.current());
        assertEquals(List.of(id(2), id(3)), queue.orderedIds());
    }

    @Test
    void select_previousCyclesOccupiedSlotsRegardlessOfHistory() {
        MusicCenterQueue queue = new MusicCenterQueue(threeDiscs(), RepeatMode.OFF, false, new Random(1));

        assertEquals(Optional.of(id(1)), queue.select(id(1)));
        assertEquals(Optional.of(id(2)), queue.select(id(2)));
        assertEquals(Optional.of(id(3)), queue.select(id(3)));
        assertEquals(List.of(id(1), id(2)), queue.history());

        assertEquals(Optional.of(id(2)), queue.previous());
        assertEquals(Optional.of(id(1)), queue.previous());
        assertEquals(Optional.of(id(3)), queue.previous());
        assertEquals(Optional.of(id(2)), queue.previous());
        assertEquals(Optional.of(id(2)), queue.current());
    }

    @Test
    void select_sameCurrent_staysCurrentWithoutDuplicateHistory() {
        MusicCenterQueue queue = new MusicCenterQueue(threeDiscs(), RepeatMode.OFF, false, new Random(1));
        queue.select(id(1));
        queue.select(id(2));

        assertEquals(Optional.of(id(2)), queue.select(id(2)));

        assertEquals(Optional.of(id(2)), queue.current());
        assertEquals(List.of(id(1)), queue.history());
    }

    @Test
    void select_missingDisc_rejected() {
        MusicCenterQueue queue = new MusicCenterQueue(threeDiscs(), RepeatMode.QUEUE, false, new Random(1));
        queue.select(id(1));

        assertTrue(queue.select(id(99)).isEmpty());

        assertEquals(Optional.of(id(1)), queue.current());
        assertTrue(queue.history().isEmpty());
    }

    @Test
    void previous_linearSkipsRemovedDiscs() {
        MusicCenterQueue queue = new MusicCenterQueue(threeDiscs(), RepeatMode.QUEUE, false, new Random(1));
        queue.select(id(1));
        queue.select(id(2));
        queue.select(id(3));
        assertTrue(queue.removeDisc(id(2)));

        assertEquals(Optional.of(id(1)), queue.previous());
        assertEquals(Optional.of(id(3)), queue.previous());
    }

    @Test
    void previous_worksWithRepeatOne() {
        MusicCenterQueue queue = new MusicCenterQueue(threeDiscs(), RepeatMode.ONE, false, new Random(1));
        queue.select(id(1));
        queue.select(id(2));

        assertEquals(Optional.of(id(1)), queue.previous());
        assertEquals(Optional.of(id(1)), queue.finishCurrent());
    }

    @Test
    void history_isBoundedDuringInfiniteRepeat() {
        MusicCenterQueue queue = new MusicCenterQueue(threeDiscs(), RepeatMode.QUEUE, false, new Random(1));
        queue.start();
        for (int i = 0; i < 10_000; i++) {
            queue.finishCurrent();
        }

        assertEquals(MusicCenterQueue.MAX_HISTORY_SIZE, queue.history().size());
        assertTrue(queue.history().size() <= MusicCenterQueue.MAX_HISTORY_SIZE);
        assertThrows(UnsupportedOperationException.class, () -> queue.history().add(id(99)));
    }

    @Test
    void trackFailed_linearSinglePassEvenWithRepeat() {
        for (RepeatMode mode : List.of(RepeatMode.QUEUE, RepeatMode.ONE)) {
            MusicCenterQueue queue = new MusicCenterQueue(threeDiscs(), mode, false, new Random(1));
            assertEquals(Optional.of(id(1)), queue.start());

            assertEquals(Optional.of(id(2)), queue.trackFailed());
            assertEquals(Optional.of(id(3)), queue.trackFailed());
            assertTrue(queue.trackFailed().isEmpty());
            assertTrue(queue.current().isEmpty());
            assertTrue(queue.history().isEmpty());
        }
    }

    @Test
    void trackFailed_linearWithoutRepeatDoesNotWrap() {
        MusicCenterQueue queue = new MusicCenterQueue(threeDiscs(), RepeatMode.OFF, false, new Random(1));
        queue.select(id(2));

        assertEquals(Optional.of(id(3)), queue.trackFailed());
        assertTrue(queue.trackFailed().isEmpty());
        assertTrue(queue.current().isEmpty());
    }

    @Test
    void trackFailed_shuffleSinglePassEvenWithRepeat() {
        MusicCenterQueue queue = new MusicCenterQueue(threeDiscs(), RepeatMode.QUEUE, true, new Random(21));

        Set<UUID> tried = new LinkedHashSet<>();
        tried.add(queue.start().orElseThrow());
        while (true) {
            Optional<UUID> next = queue.trackFailed();
            if (next.isEmpty()) {
                break;
            }
            assertTrue(tried.add(next.get()));
        }

        assertEquals(Set.of(id(1), id(2), id(3)), tried);
        assertTrue(queue.current().isEmpty());
    }

    @Test
    void trackFailed_shuffleWithoutRepeatDoesNotStartNewCycle() {
        MusicCenterQueue queue = new MusicCenterQueue(
                List.of(
                        disc(id(1), 0, "a"),
                        disc(id(2), 1, "b"),
                        disc(id(3), 2, "c"),
                        disc(id(4), 3, "d")),
                RepeatMode.OFF, true, new Random(13));
        UUID first = queue.start().orElseThrow();
        UUID second = queue.finishCurrent().orElseThrow();

        Set<UUID> failedInCycle = new LinkedHashSet<>();
        failedInCycle.add(second);
        while (true) {
            Optional<UUID> next = queue.trackFailed();
            if (next.isEmpty()) {
                break;
            }
            failedInCycle.add(next.get());
        }

        assertEquals(3, failedInCycle.size());
        assertFalse(failedInCycle.contains(first));
        assertTrue(queue.current().isEmpty());
    }

    @Test
    void trackFailed_scanResetsAfterManualTransition() {
        MusicCenterQueue queue = new MusicCenterQueue(threeDiscs(), RepeatMode.QUEUE, false, new Random(1));
        queue.start();

        assertEquals(Optional.of(id(2)), queue.trackFailed());
        assertEquals(Optional.of(id(3)), queue.skipToNext());
        assertEquals(Optional.of(id(1)), queue.trackFailed());
    }

    @Test
    void shuffleAndRepeatSettings_areIndependentAndDoNotRestartCurrent() {
        MusicCenterQueue queue = new MusicCenterQueue(threeDiscs(), RepeatMode.OFF, false, new Random(4));
        assertEquals(Optional.of(id(1)), queue.start());

        queue.setShuffle(true);
        assertEquals(Optional.of(id(1)), queue.current());
        assertTrue(queue.isShuffle());
        assertEquals(RepeatMode.OFF, queue.repeatMode());

        queue.setRepeatMode(RepeatMode.QUEUE);
        assertEquals(RepeatMode.QUEUE, queue.repeatMode());
        assertTrue(queue.isShuffle());
        assertEquals(Optional.of(id(1)), queue.current());

        UUID next = queue.skipToNext().orElseThrow();
        assertNotEquals(id(1), next);
        assertEquals(Optional.of(next), queue.current());

        queue.setShuffle(false);
        assertFalse(queue.isShuffle());
        assertEquals(Optional.of(next), queue.current());
        List<UUID> order = queue.orderedIds();
        UUID expectedNext = order.get((order.indexOf(next) + 1) % order.size());
        assertEquals(Optional.of(expectedNext), queue.skipToNext());
    }

    @Test
    void rebindSlots_shiftedDiscThenAddAtOldSlot_allowed() {
        MusicCenterQueue queue = new MusicCenterQueue(List.of(disc(id(1), 0, "a")),
                RepeatMode.OFF, false, new Random(1));
        assertEquals(Optional.of(id(1)), queue.start());

        queue.rebindSlots(List.of(disc(id(1), 1, "a"), disc(id(2), 0, "b")));
        queue.addDisc(disc(id(2), 0, "b"));

        assertEquals(List.of(id(2), id(1)), queue.orderedIds());
        assertEquals(Optional.of(id(1)), queue.current());
    }

    @Test
    void rebindSlots_simultaneousShiftAndAdd_keepsCurrentAndHistory() {
        MusicCenterQueue queue = new MusicCenterQueue(
                List.of(disc(id(1), 0, "a"), disc(id(2), 2, "b")),
                RepeatMode.QUEUE, false, new Random(1));
        assertEquals(Optional.of(id(1)), queue.start());
        assertEquals(Optional.of(id(2)), queue.skipToNext());

        queue.rebindSlots(List.of(
                disc(id(3), 0, "c"),
                disc(id(1), 1, "a"),
                disc(id(2), 2, "b")));
        queue.addDisc(disc(id(3), 0, "c"));

        assertEquals(List.of(id(3), id(1), id(2)), queue.orderedIds());
        assertEquals(Optional.of(id(2)), queue.current());
        assertEquals(Optional.of(id(1)), queue.previous());
    }

    @Test
    void manualLinearTransitions_cycleOccupiedSlotsForEveryRepeatMode() {
        for (RepeatMode mode : RepeatMode.values()) {
            MusicCenterQueue queue = new MusicCenterQueue(threeDiscs(), mode, false, new Random(1));
            assertEquals(Optional.of(id(1)), queue.start());
            assertEquals(Optional.of(id(2)), queue.skipToNext());
            assertEquals(Optional.of(id(3)), queue.skipToNext());
            assertEquals(Optional.of(id(1)), queue.skipToNext());
            assertEquals(Optional.of(id(3)), queue.previous());
            assertEquals(Optional.of(id(2)), queue.previous());
            assertEquals(Optional.of(id(1)), queue.previous());

            assertEquals(Optional.of(id(3)), queue.select(id(3)));
            assertEquals(Optional.of(id(1)), queue.skipToNext());
            assertEquals(Optional.of(id(3)), queue.previous());
        }
    }

    @Test
    void manualTransitions_singleDiscCycleForEveryRepeatModeAndShuffle() {
        for (RepeatMode mode : RepeatMode.values()) {
            for (boolean shuffle : new boolean[]{false, true}) {
                MusicCenterQueue queue = new MusicCenterQueue(
                        List.of(disc(id(1), 0, "a")), mode, shuffle, new Random(1));
                assertEquals(Optional.of(id(1)), queue.select(id(1)));
                assertEquals(Optional.of(id(1)), queue.skipToNext());
                assertEquals(Optional.of(id(1)), queue.previous());
                assertEquals(Optional.of(id(1)), queue.current());
            }
        }
    }

    @Test
    void shuffle_manualTransitions_replayForwardHistoryThenStartNewCycleEvenRepeatOff() {
        MusicCenterQueue queue = new MusicCenterQueue(threeDiscs(), RepeatMode.OFF, true, new Random(7));
        UUID first = queue.start().orElseThrow();
        UUID second = queue.skipToNext().orElseThrow();
        UUID third = queue.skipToNext().orElseThrow();
        assertEquals(Set.of(id(1), id(2), id(3)), new LinkedHashSet<>(List.of(first, second, third)));

        assertEquals(Optional.of(second), queue.previous());
        assertEquals(Optional.of(first), queue.previous());
        assertEquals(Optional.of(second), queue.skipToNext());
        assertEquals(Optional.of(third), queue.skipToNext());

        UUID nextCycleFirst = queue.skipToNext().orElseThrow();
        assertNotEquals(third, nextCycleFirst);
        Set<UUID> nextCycle = new LinkedHashSet<>();
        nextCycle.add(nextCycleFirst);
        nextCycle.add(queue.skipToNext().orElseThrow());
        nextCycle.add(queue.skipToNext().orElseThrow());
        assertEquals(Set.of(id(1), id(2), id(3)), nextCycle);
    }

    @Test
    void shuffle_previousAndForwardReplay_skipRemovedDiscs() {
        MusicCenterQueue queue = new MusicCenterQueue(threeDiscs(), RepeatMode.OFF, true, new Random(7));
        UUID first = queue.start().orElseThrow();
        UUID second = queue.skipToNext().orElseThrow();
        UUID third = queue.skipToNext().orElseThrow();
        assertEquals(Optional.of(second), queue.previous());
        assertEquals(Optional.of(first), queue.previous());

        assertTrue(queue.removeDisc(second));
        assertEquals(Optional.of(third), queue.skipToNext());
        assertEquals(Optional.of(first), queue.skipToNext());

        MusicCenterQueue historyQueue = new MusicCenterQueue(threeDiscs(), RepeatMode.OFF, true, new Random(7));
        UUID historyFirst = historyQueue.start().orElseThrow();
        UUID historySecond = historyQueue.skipToNext().orElseThrow();
        historyQueue.skipToNext().orElseThrow();
        assertTrue(historyQueue.removeDisc(historySecond));
        assertEquals(Optional.of(historyFirst), historyQueue.previous());
    }

    @Test
    void shuffle_select_clearsStaleForwardHistory() {
        MusicCenterQueue queue = new MusicCenterQueue(threeDiscs(), RepeatMode.OFF, true, new Random(7));
        UUID first = queue.start().orElseThrow();
        UUID second = queue.skipToNext().orElseThrow();
        UUID third = queue.skipToNext().orElseThrow();
        assertEquals(Optional.of(second), queue.previous());
        assertEquals(Optional.of(first), queue.previous());

        assertEquals(Optional.of(second), queue.select(second));
        UUID selectedNext = queue.skipToNext().orElseThrow();
        assertEquals(third, selectedNext);
    }

    @Test
    void shuffle_naturalFinish_keepsRepeatOffRulesInsteadOfForwardHistory() {
        MusicCenterQueue queue = new MusicCenterQueue(threeDiscs(), RepeatMode.OFF, true, new Random(7));
        UUID first = queue.start().orElseThrow();
        UUID second = queue.finishCurrent().orElseThrow();
        UUID unplayed = Set.of(id(1), id(2), id(3)).stream()
                .filter(candidate -> !candidate.equals(first) && !candidate.equals(second))
                .findFirst()
                .orElseThrow();

        assertEquals(Optional.of(first), queue.previous());
        assertEquals(Optional.of(unplayed), queue.finishCurrent());
        assertTrue(queue.finishCurrent().isEmpty());
        assertTrue(queue.current().isEmpty());
    }

    @Test
    void shuffle_previousWithoutHistory_cyclesOccupiedSlots() {
        MusicCenterQueue queue = new MusicCenterQueue(
                List.of(disc(id(1), 0, "a"), disc(id(2), 1, "b"), disc(id(3), 2, "c")),
                RepeatMode.OFF, true, new Random(7));
        assertEquals(Optional.of(id(1)), queue.select(id(1)));

        assertEquals(Optional.of(id(3)), queue.previous());
        assertEquals(Optional.of(id(2)), queue.previous());
        assertEquals(Optional.of(id(1)), queue.previous());
    }

    private static List<UUID> playSequence(MusicCenterQueue queue, int length) {
        List<UUID> sequence = new ArrayList<>();
        sequence.add(queue.start().orElseThrow());
        for (int i = 1; i < length; i++) {
            sequence.add(queue.finishCurrent().orElseThrow());
        }
        return sequence;
    }
}
