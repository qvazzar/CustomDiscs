package me.Navoei.customdiscsplugin.musiccenter;

import org.junit.jupiter.api.Test;

import javax.annotation.Nullable;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Random;
import java.util.Set;
import java.util.UUID;
import java.util.logging.Logger;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

class CenterPlaybackSessionTest {

    private static final UUID CENTER_ID = UUID.fromString("00000000-0000-0000-0000-0000000000c1");
    private static final UUID WORLD_ID = UUID.fromString("00000000-0000-0000-0000-0000000000a1");
    private static final CenterPosition POSITION = new CenterPosition(WORLD_ID, 10, 64, 10);
    private static final Logger LOGGER = Logger.getAnonymousLogger();
    private static final Logger QUIET_LOGGER = Logger.getAnonymousLogger();
    static {
        LOGGER.setUseParentHandlers(false);
        QUIET_LOGGER.setFilter(record -> false);
    }

    private static UUID id(int value) {
        return new UUID(0L, value);
    }

    private static DiscRecord disc(UUID id, int slot, String song) {
        return new DiscRecord(id, CENTER_ID, slot, song.getBytes(StandardCharsets.UTF_8), 0L, 0L);
    }

    private static CenterTrack.CustomTrack track(UUID discId) {
        return new CenterTrack.CustomTrack(Path.of("musicdata", discId + ".wav"), "Song " + discId, 16f);
    }

    @Test
    void start_playsFirstSlotAndStopKeepsSelection() {
        TestFixtures fixtures = new TestFixtures();
        fixtures.resolver.resolveAll = true;
        CenterPlaybackSession session = fixtures.session(
                List.of(disc(id(2), 9, "b"), disc(id(1), 0, "a")), false, RepeatMode.OFF, null);

        assertTrue(session.start());

        assertEquals(List.of(id(1)), fixtures.output.startedIds());
        assertEquals(id(1), session.status().currentDiscId());
        assertEquals("Song " + id(1), session.status().currentTitle());
        assertTrue(session.status().playing());
        assertTrue(fixtures.settings.changes.stream()
                .anyMatch(settings -> id(1).equals(settings.selectedDiscId())));

        TestHandle handle = fixtures.output.lastHandle();
        assertTrue(session.stop());
        assertTrue(handle.stopped);
        assertFalse(session.status().playing());
        assertEquals(id(1), session.status().currentDiscId());
    }

    @Test
    void naturalCompletion_advancesThroughMixedQueueThenStops() {
        TestFixtures fixtures = new TestFixtures();
        fixtures.resolver.resolveAll = true;
        fixtures.resolver.tracks.put(id(1), track(id(1)));
        fixtures.resolver.tracks.put(id(2), new CenterTrack.VanillaTrack(7, 100L, "Vanilla " + id(2), 16f));
        CenterPlaybackSession session = fixtures.session(
                List.of(disc(id(1), 0, "a"), disc(id(2), 1, "b")), false, RepeatMode.OFF, null);

        assertTrue(session.start());
        long firstGeneration = session.status().generation();
        fixtures.output.emit(firstGeneration, CenterPlaybackEvent.COMPLETED, null);
        fixtures.scheduler.flush();

        assertEquals(List.of(id(1), id(2)), fixtures.output.startedIds());
        assertTrue(session.status().vanillaTrack());
        assertEquals(id(2), session.status().currentDiscId());

        long secondGeneration = session.status().generation();
        fixtures.output.emit(secondGeneration, CenterPlaybackEvent.COMPLETED, null);
        fixtures.scheduler.flush();

        assertFalse(session.status().playing());
        assertNull(session.status().currentDiscId());
        assertEquals(2, fixtures.output.startedIds().size());
    }

    @Test
    void repeatOne_repeatsSameDiscOnNaturalCompletion() {
        TestFixtures fixtures = new TestFixtures();
        fixtures.resolver.resolveAll = true;
        CenterPlaybackSession session = fixtures.session(
                List.of(disc(id(1), 0, "a")), false, RepeatMode.ONE, null);

        assertTrue(session.start());
        long generation = session.status().generation();
        fixtures.output.emit(generation, CenterPlaybackEvent.COMPLETED, null);
        fixtures.scheduler.flush();

        assertEquals(List.of(id(1), id(1)), fixtures.output.startedIds());
        assertTrue(session.status().playing());
        assertEquals(id(1), session.status().currentDiscId());
    }

    @Test
    void manualStop_lateCallbackDoesNotAdvanceOrStopNext() {
        TestFixtures fixtures = new TestFixtures();
        fixtures.resolver.resolveAll = true;
        CenterPlaybackSession session = fixtures.session(
                List.of(disc(id(1), 0, "a"), disc(id(2), 1, "b")), false, RepeatMode.OFF, null);
        assertTrue(session.start());
        long oldGeneration = session.status().generation();
        TestHandle oldHandle = fixtures.output.lastHandle();

        assertTrue(session.stop());
        assertTrue(oldHandle.stopped);
        fixtures.output.emit(oldGeneration, CenterPlaybackEvent.COMPLETED, null);
        fixtures.output.emit(oldGeneration, CenterPlaybackEvent.ERROR, "broken");
        fixtures.scheduler.flush();

        assertEquals(List.of(id(1)), fixtures.output.startedIds());
        assertFalse(session.status().playing());
        assertTrue(fixtures.notifier.problems.isEmpty());
    }

    @Test
    void staleCallbackQueuedBeforeReplacement_doesNotTouchNewPlayback() {
        TestFixtures fixtures = new TestFixtures();
        fixtures.resolver.resolveAll = true;
        CenterPlaybackSession session = fixtures.session(
                List.of(disc(id(1), 0, "a"), disc(id(2), 1, "b"), disc(id(3), 2, "c")), false, RepeatMode.OFF, null);
        assertTrue(session.start());
        long firstGeneration = session.status().generation();
        TestHandle firstHandle = fixtures.output.lastHandle();

        fixtures.output.emit(firstGeneration, CenterPlaybackEvent.COMPLETED, null);
        assertEquals(1, fixtures.scheduler.pending.size());

        assertTrue(session.next());
        assertTrue(firstHandle.stopped);
        TestHandle secondHandle = fixtures.output.lastHandle();
        assertFalse(secondHandle.stopped);
        long secondGeneration = session.status().generation();

        fixtures.scheduler.flush();
        assertEquals(id(2), session.status().currentDiscId());
        assertTrue(session.status().playing());
        assertFalse(secondHandle.stopped);
        assertEquals(List.of(id(1), id(2)), fixtures.output.startedIds());

        fixtures.output.emit(secondGeneration, CenterPlaybackEvent.COMPLETED, null);
        fixtures.scheduler.flush();
        assertEquals(id(3), session.status().currentDiscId());
        assertEquals(List.of(id(1), id(2), id(3)), fixtures.output.startedIds());
    }

    @Test
    void unavailableFile_skipsToNextAndKeepsQueueItems() {
        TestFixtures fixtures = new TestFixtures();
        fixtures.resolver.resolveAll = true;
        fixtures.resolver.tracks.remove(id(1));
        fixtures.resolver.unavailable.put(id(1),
                new TrackResolution.Unavailable(CenterTrackProblem.CUSTOM_FILE_UNAVAILABLE, "Broken", "missing"));
        CenterPlaybackSession session = fixtures.session(
                List.of(disc(id(1), 0, "a"), disc(id(2), 1, "b")), false, RepeatMode.OFF, null);

        assertTrue(session.start());

        assertEquals(List.of(id(2)), fixtures.output.startedIds());
        assertEquals(1, fixtures.notifier.problems.size());
        assertEquals(CenterTrackProblem.CUSTOM_FILE_UNAVAILABLE, fixtures.notifier.problems.getFirst());
        assertEquals(List.of(id(1), id(2)), session.status().order());
        assertEquals(id(2), session.status().currentDiscId());
    }

    @Test
    void unavailableQueue_onePassLimit_evenWithRepeat() {
        for (RepeatMode mode : RepeatMode.values()) {
            TestFixtures fixtures = new TestFixtures();
            fixtures.resolver.resolveAll = false;
            List<DiscRecord> discs = List.of(disc(id(1), 0, "a"), disc(id(2), 1, "b"), disc(id(3), 2, "c"));
            for (DiscRecord disc : discs) {
                fixtures.resolver.unavailable.put(disc.id(),
                        new TrackResolution.Unavailable(CenterTrackProblem.CUSTOM_FILE_UNAVAILABLE,
                                "Disc " + disc.id(), "missing"));
            }
            CenterPlaybackSession session = fixtures.session(discs, false, mode, null);

            assertFalse(session.start());

            assertEquals(3, fixtures.notifier.problems.size(), "mode=" + mode);
            assertTrue(fixtures.output.startedIds().isEmpty());
            assertFalse(session.status().playing());
            assertEquals(List.of(id(1), id(2), id(3)), session.status().order());
        }
    }

    @Test
    void outputFailure_onePassLimitAndKeepsItems() {
        for (RepeatMode mode : RepeatMode.values()) {
            TestFixtures fixtures = new TestFixtures();
            fixtures.resolver.resolveAll = true;
            fixtures.output.returnNull = true;
            List<DiscRecord> discs = List.of(disc(id(1), 0, "a"), disc(id(2), 1, "b"), disc(id(3), 2, "c"));
            CenterPlaybackSession session = fixtures.session(discs, false, mode, null);

            assertFalse(session.start());

            assertEquals(3, fixtures.output.startAttempts);
            assertEquals(3, fixtures.notifier.problems.size(), "mode=" + mode);
            assertTrue(fixtures.output.startedIds().isEmpty());
            assertFalse(session.status().playing());
            assertEquals(List.of(id(1), id(2), id(3)), session.status().order());
        }
    }

    @Test
    void playbackError_advancesAndStopsAfterOnePass() {
        for (RepeatMode mode : RepeatMode.values()) {
            TestFixtures fixtures = new TestFixtures();
            fixtures.resolver.resolveAll = true;
            List<DiscRecord> discs = List.of(disc(id(1), 0, "a"), disc(id(2), 1, "b"), disc(id(3), 2, "c"));
            CenterPlaybackSession session = fixtures.session(discs, false, mode, null);

            assertTrue(session.start());
            for (int attempt = 0; attempt < 3; attempt++) {
                long generation = session.status().generation();
                fixtures.output.emit(generation, CenterPlaybackEvent.ERROR, "corrupted file");
                fixtures.scheduler.flush();
            }

            assertEquals(3, fixtures.output.startAttempts, "mode=" + mode);
            assertEquals(3, fixtures.notifier.problems.size(), "mode=" + mode);
            assertFalse(session.status().playing());
            assertEquals(List.of(id(1), id(2), id(3)), session.status().order());
        }
    }

    @Test
    void refreshLibrary_reorderKeepsPlayingAndRemovalAdvances() {
        TestFixtures fixtures = new TestFixtures();
        fixtures.resolver.resolveAll = true;
        CenterPlaybackSession session = fixtures.session(
                List.of(disc(id(1), 0, "a"), disc(id(2), 1, "b"), disc(id(3), 2, "c")),
                false, RepeatMode.QUEUE, null);
        assertTrue(session.start());
        TestHandle first = fixtures.output.lastHandle();

        session.refreshLibrary(List.of(disc(id(3), 0, "c"), disc(id(2), 1, "b"), disc(id(1), 2, "a")));

        assertFalse(first.stopped);
        assertEquals(List.of(id(3), id(2), id(1)), session.status().order());
        assertEquals(id(1), session.status().currentDiscId());
        assertEquals(1, fixtures.output.starts.size());

        session.refreshLibrary(List.of(disc(id(3), 0, "c"), disc(id(2), 1, "b")));

        assertTrue(first.stopped);
        assertEquals(List.of(id(3), id(2)), session.status().order());
        assertEquals(List.of(id(1), id(3)), fixtures.output.startedIds());
        assertTrue(session.status().playing());
        assertEquals(id(3), session.status().currentDiscId());
    }

    @Test
    void controls_nextPreviousSelectAndSettings() {
        TestFixtures fixtures = new TestFixtures();
        fixtures.resolver.resolveAll = true;
        CenterPlaybackSession session = fixtures.session(
                List.of(disc(id(1), 0, "a"), disc(id(2), 1, "b"), disc(id(3), 2, "c")),
                false, RepeatMode.QUEUE, null);

        assertTrue(session.start());
        assertTrue(session.next());
        assertEquals(id(2), session.status().currentDiscId());
        assertTrue(session.previous());
        assertEquals(id(1), session.status().currentDiscId());
        assertEquals(Optional.of(id(3)), session.selectDisc(id(3)));
        assertEquals(id(3), session.status().currentDiscId());

        session.setShuffle(true);
        session.setRepeatMode(RepeatMode.ONE);
        assertTrue(session.status().shuffle());
        assertEquals(RepeatMode.ONE, session.status().repeatMode());
        assertEquals(id(3), fixtures.settings.last().selectedDiscId());
        assertTrue(fixtures.settings.changes.size() >= 4);

        assertFalse(session.selectDisc(id(99)).isPresent());
        assertTrue(session.next());
        assertTrue(session.isPlaying());
    }

    @Test
    void dispose_stopsPlaybackAndIgnoresCallbacks() {
        TestFixtures fixtures = new TestFixtures();
        fixtures.resolver.resolveAll = true;
        CenterPlaybackSession session = fixtures.session(
                List.of(disc(id(1), 0, "a"), disc(id(2), 1, "b")), false, RepeatMode.OFF, null);
        assertTrue(session.start());
        long generation = session.status().generation();
        TestHandle handle = fixtures.output.lastHandle();

        session.dispose();
        assertTrue(handle.stopped);
        assertFalse(session.status().playing());
        fixtures.output.emit(generation, CenterPlaybackEvent.COMPLETED, null);
        fixtures.scheduler.flush();

        assertEquals(List.of(id(1)), fixtures.output.startedIds());
        assertFalse(session.start());
    }

    @Test
    void stopThenStart_replaysSelectedDiscFromBeginning() {
        TestFixtures fixtures = new TestFixtures();
        fixtures.resolver.resolveAll = true;
        CenterPlaybackSession session = fixtures.session(
                List.of(disc(id(1), 0, "a"), disc(id(2), 1, "b")), false, RepeatMode.OFF, null);
        assertTrue(session.selectDisc(id(2)).isPresent());
        assertTrue(session.stop());

        assertTrue(session.start());

        assertEquals(List.of(id(2), id(2)), fixtures.output.startedIds());
        assertEquals(id(2), session.status().currentDiscId());
        assertTrue(session.status().playing());
    }

    @Test
    void restoredSelection_startUsesSelectedDisc() {
        TestFixtures fixtures = new TestFixtures();
        fixtures.resolver.resolveAll = true;
        CenterPlaybackSession session = fixtures.session(
                List.of(disc(id(1), 0, "a"), disc(id(2), 1, "b")), false, RepeatMode.QUEUE, id(2));

        assertEquals(id(2), session.status().currentDiscId());
        assertTrue(session.start());

        assertEquals(List.of(id(2)), fixtures.output.startedIds());
        assertEquals(id(2), session.status().currentDiscId());
    }

    @Test
    void endOfQueueCycle_startsFromBeginningOnManualStart() {
        TestFixtures fixtures = new TestFixtures();
        fixtures.resolver.resolveAll = true;
        CenterPlaybackSession session = fixtures.session(
                List.of(disc(id(1), 0, "a"), disc(id(2), 1, "b")), false, RepeatMode.OFF, null);
        assertTrue(session.start());
        fixtures.output.emit(session.status().generation(), CenterPlaybackEvent.COMPLETED, null);
        fixtures.scheduler.flush();
        fixtures.output.emit(session.status().generation(), CenterPlaybackEvent.COMPLETED, null);
        fixtures.scheduler.flush();
        assertNull(session.status().currentDiscId());

        assertTrue(session.start());

        assertEquals(List.of(id(1), id(2), id(1)), fixtures.output.startedIds());
        assertEquals(id(1), session.status().currentDiscId());
    }

    @Test
    void naturalCompletion_repeatQueueWrapsAndStartsAgain() {
        TestFixtures fixtures = new TestFixtures();
        fixtures.resolver.resolveAll = true;
        CenterPlaybackSession session = fixtures.session(
                List.of(disc(id(1), 0, "a"), disc(id(2), 1, "b")), false, RepeatMode.QUEUE, null);
        assertTrue(session.start());
        fixtures.output.emit(session.status().generation(), CenterPlaybackEvent.COMPLETED, null);
        fixtures.scheduler.flush();
        fixtures.output.emit(session.status().generation(), CenterPlaybackEvent.COMPLETED, null);
        fixtures.scheduler.flush();

        assertEquals(List.of(id(1), id(2), id(1)), fixtures.output.startedIds());
        assertTrue(session.status().playing());
        assertEquals(id(1), session.status().currentDiscId());
    }

    @Test
    void refreshLibrary_shiftAndAdd_keepsCurrentPlayback() {
        TestFixtures fixtures = new TestFixtures();
        fixtures.resolver.resolveAll = true;
        CenterPlaybackSession session = fixtures.session(
                List.of(disc(id(1), 0, "a")), false, RepeatMode.OFF, null);
        assertTrue(session.start());
        TestHandle current = fixtures.output.lastHandle();

        session.refreshLibrary(List.of(disc(id(1), 1, "a"), disc(id(2), 0, "b")));

        assertFalse(current.stopped);
        assertEquals(List.of(id(2), id(1)), session.status().order());
        assertEquals(id(1), session.status().currentDiscId());
        assertEquals(1, fixtures.output.starts.size());
        assertTrue(session.status().playing());
    }

    @Test
    void refreshLibrary_simultaneousShiftAndAdd_doesNotInterruptOrThrow() {
        TestFixtures fixtures = new TestFixtures();
        fixtures.resolver.resolveAll = true;
        CenterPlaybackSession session = fixtures.session(
                List.of(disc(id(1), 0, "a"), disc(id(2), 2, "b")), false, RepeatMode.QUEUE, null);
        assertTrue(session.start());
        assertTrue(session.next());
        TestHandle current = fixtures.output.lastHandle();

        session.refreshLibrary(List.of(
                disc(id(3), 0, "c"),
                disc(id(1), 1, "a"),
                disc(id(2), 2, "b")));

        assertFalse(current.stopped);
        assertEquals(List.of(id(3), id(1), id(2)), session.status().order());
        assertEquals(id(2), session.status().currentDiscId());
        assertEquals(2, fixtures.output.starts.size());
        assertTrue(session.status().playing());
    }

    private static final class TestFixtures {
        private final TestOutput output = new TestOutput();
        private final TestResolver resolver = new TestResolver();
        private final TestScheduler scheduler = new TestScheduler();
        private final TestNotifier notifier = new TestNotifier();
        private final TestSettings settings = new TestSettings();

        private CenterPlaybackSession session(List<DiscRecord> discs, boolean shuffle, RepeatMode repeatMode,
                                              @Nullable UUID selectedDiscId) {
            return new CenterPlaybackSession(CENTER_ID, POSITION, discs, shuffle, repeatMode, selectedDiscId,
                    output, resolver, scheduler, notifier, settings, LOGGER, new Random(1));
        }
    }

    private static final class TestResolver implements CenterTrackResolver {
        private boolean resolveAll;
        private final Map<UUID, CenterTrack> tracks = new HashMap<>();
        private final Map<UUID, TrackResolution.Unavailable> unavailable = new HashMap<>();

        @Override
        public TrackResolution resolve(DiscRecord disc) {
            if (unavailable.containsKey(disc.id())) {
                return unavailable.get(disc.id());
            }
            if (!resolveAll) {
                return new TrackResolution.Unavailable(CenterTrackProblem.UNSUPPORTED_DISC,
                        "Disc " + disc.id(), "no track");
            }
            return new TrackResolution.Playable(tracks.getOrDefault(disc.id(), track(disc.id())));
        }
    }

    private static final class TestScheduler implements CenterPlaybackScheduler {
        private final Deque<Runnable> pending = new ArrayDeque<>();

        @Override
        public void runOnGameThread(Runnable task) {
            pending.add(task);
        }

        private void flush() {
            while (!pending.isEmpty()) {
                pending.removeFirst().run();
            }
        }
    }

    private static final class TestNotifier implements CenterPlaybackNotifier {
        private final List<CenterTrackProblem> problems = new ArrayList<>();

        @Override
        public void trackUnavailable(CenterPosition position, String title, CenterTrackProblem problem, String detail) {
            problems.add(problem);
        }
    }

    private static final class TestSettings implements java.util.function.Consumer<CenterPlaybackSettings> {
        private final List<CenterPlaybackSettings> changes = new ArrayList<>();

        @Override
        public void accept(CenterPlaybackSettings settings) {
            changes.add(settings);
        }

        private CenterPlaybackSettings last() {
            return changes.getLast();
        }
    }

    private static final class TestHandle implements CenterPlaybackOutput.StartedPlayback {
        private final UUID discId;
        private final CenterTrack track;
        private boolean stopped;

        private TestHandle(UUID discId, CenterTrack track) {
            this.discId = discId;
            this.track = track;
        }

        @Override
        public void stop() {
            stopped = true;
        }
    }

    private static final class TestOutput implements CenterPlaybackOutput {
        private boolean returnNull;
        private int startAttempts;
        private final List<StartRecord> starts = new ArrayList<>();
        private final Map<Long, Events> eventsByGeneration = new HashMap<>();

        @Override
        public StartedPlayback start(CenterTrack track, long generation, Events events) {
            startAttempts++;
            if (returnNull) {
                return null;
            }
            UUID discId = extractDiscId(track);
            TestHandle handle = new TestHandle(discId, track);
            starts.add(new StartRecord(discId, generation, handle));
            eventsByGeneration.put(generation, events);
            return handle;
        }

        private List<UUID> startedIds() {
            return starts.stream().map(StartRecord::discId).toList();
        }

        private TestHandle lastHandle() {
            return starts.getLast().handle();
        }

        private void emit(long generation, CenterPlaybackEvent event, @Nullable String detail) {
            eventsByGeneration.get(generation).onFinished(generation, event, detail);
        }

        private static UUID extractDiscId(CenterTrack track) {
            String title = track.title();
            return UUID.fromString(title.substring(title.length() - 36));
        }

        private record StartRecord(UUID discId, long generation, TestHandle handle) {
        }
    }
}
