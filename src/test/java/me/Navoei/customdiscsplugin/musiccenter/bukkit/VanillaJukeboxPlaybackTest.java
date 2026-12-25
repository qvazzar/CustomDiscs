package me.Navoei.customdiscsplugin.musiccenter.bukkit;

import me.Navoei.customdiscsplugin.musiccenter.CenterPlaybackEvent;
import me.Navoei.customdiscsplugin.musiccenter.CenterPlaybackOutput;
import me.Navoei.customdiscsplugin.musiccenter.CenterTrack;

import io.papermc.paper.threadedregions.scheduler.ScheduledTask;

import org.bukkit.Effect;
import org.bukkit.Location;
import org.bukkit.World;
import org.bukkit.entity.Player;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.function.Function;
import java.util.logging.Logger;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.clearInvocations;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class VanillaJukeboxPlaybackTest {

    private static final UUID CENTER_ID = UUID.fromString("00000000-0000-0000-0000-0000000000c2");
    private static final Logger LOGGER = Logger.getAnonymousLogger();

    private World world;
    private Location soundLocation;
    private Player playerOne;
    private Player playerTwo;
    private UUID playerOneId;
    private UUID playerTwoId;
    private Map<UUID, Player> players;
    private Function<UUID, Player> lookup;
    private List<Runnable> timers;
    private List<ScheduledTask> scheduledTasks;
    private List<CenterPlaybackEvent> events;

    @BeforeEach
    void setUp() {
        world = mock(World.class);
        soundLocation = new Location(world, 0.5d, 64.5d, 0.5d);
        playerOne = mock(Player.class);
        playerTwo = mock(Player.class);
        playerOneId = UUID.fromString("00000000-0000-0000-0000-0000000000a1");
        playerTwoId = UUID.fromString("00000000-0000-0000-0000-0000000000a2");
        players = new HashMap<>();
        players.put(playerOneId, playerOne);
        players.put(playerTwoId, playerTwo);
        lookup = players::get;
        timers = new ArrayList<>();
        scheduledTasks = new ArrayList<>();
        events = new ArrayList<>();
        when(playerOne.getWorld()).thenReturn(world);
        when(playerTwo.getWorld()).thenReturn(world);
        when(playerOne.isOnline()).thenReturn(true);
        when(playerTwo.isOnline()).thenReturn(true);
    }

    @Test
    void timerEnd_sendsPositionalStopAndCompletesOnce() {
        CenterTrack.VanillaTrack track = new CenterTrack.VanillaTrack(42, 100L, "Cat", 16f);
        VanillaJukeboxPlayback playback = start(track, 7L);

        assertNotNull(playback);
        verify(playerOne).playEffect(any(Location.class), eq(Effect.RECORD_PLAY), eq(42));
        verify(playerTwo).playEffect(any(Location.class), eq(Effect.RECORD_PLAY), eq(42));

        timers.getFirst().run();

        assertEquals(List.of(CenterPlaybackEvent.COMPLETED), events);
        verify(playerOne, times(1)).playEffect(any(Location.class), eq(Effect.SOUND_STOP_JUKEBOX_SONG), eq(0));
        verify(playerTwo, times(1)).playEffect(any(Location.class), eq(Effect.SOUND_STOP_JUKEBOX_SONG), eq(0));

        timers.getFirst().run();
        playback.stop();
        assertEquals(1, events.size());
        verify(playerOne, times(1)).playEffect(any(Location.class), eq(Effect.SOUND_STOP_JUKEBOX_SONG), eq(0));
    }

    @Test
    void partialStartException_stopsStartedRecipientsAndCancelsTimer() {
        CenterTrack.VanillaTrack track = new CenterTrack.VanillaTrack(42, 100L, "Cat", 16f);
        doThrow(new RuntimeException("send failed"))
                .when(playerTwo).playEffect(any(Location.class), eq(Effect.RECORD_PLAY), eq(42));

        VanillaJukeboxPlayback playback = start(track, 9L);

        assertNull(playback);
        verify(playerOne).playEffect(any(Location.class), eq(Effect.RECORD_PLAY), eq(42));
        verify(playerOne).playEffect(any(Location.class), eq(Effect.SOUND_STOP_JUKEBOX_SONG), eq(0));
        verify(scheduledTasks.getFirst()).cancel();
        assertTrue(events.isEmpty());
    }

    @Test
    void stoppedSessionTimer_doesNotAffectLaterSession() {
        CenterTrack.VanillaTrack track = new CenterTrack.VanillaTrack(42, 100L, "Cat", 16f);

        VanillaJukeboxPlayback first = start(track, 11L);
        assertNotNull(first);
        first.stop();
        verify(playerOne, times(1)).playEffect(any(Location.class), eq(Effect.SOUND_STOP_JUKEBOX_SONG), eq(0));
        clearInvocations(playerOne);
        timers.getFirst().run();
        assertTrue(events.isEmpty());
        verify(playerOne, never()).playEffect(any(Location.class), eq(Effect.SOUND_STOP_JUKEBOX_SONG), eq(0));

        VanillaJukeboxPlayback second = start(track, 12L);
        assertNotNull(second);
        timers.get(1).run();

        assertEquals(List.of(CenterPlaybackEvent.COMPLETED), events);
        verify(playerOne, times(1)).playEffect(any(Location.class), eq(Effect.SOUND_STOP_JUKEBOX_SONG), eq(0));
    }

    @Test
    void scheduleFailure_doesNotSendStartEffects() {
        CenterTrack.VanillaTrack track = new CenterTrack.VanillaTrack(42, 100L, "Cat", 16f);
        VanillaJukeboxPlayback.TimerScheduler failing = (location, delay, action) -> null;

        CenterPlaybackOutput.Events callbacks = (generation, event, detail) -> events.add(event);
        VanillaJukeboxPlayback playback = VanillaJukeboxPlayback.start(track, 5L, world, soundLocation,
                List.of(playerOneId, playerTwoId), lookup, failing, callbacks, CENTER_ID, LOGGER);

        assertNull(playback);
        verify(playerOne, never()).playEffect(any(Location.class), eq(Effect.RECORD_PLAY), eq(42));
        assertTrue(events.isEmpty());
    }

    private VanillaJukeboxPlayback start(CenterTrack.VanillaTrack track, long generation) {
        VanillaJukeboxPlayback.TimerScheduler scheduler = (location, delay, action) -> {
            timers.add(action);
            ScheduledTask task = mock(ScheduledTask.class);
            scheduledTasks.add(task);
            return task;
        };
        return VanillaJukeboxPlayback.start(track, generation, world, soundLocation,
                List.of(playerOneId, playerTwoId), lookup, scheduler,
                (finishedGeneration, event, detail) -> {
                    assertEquals(generation, finishedGeneration);
                    events.add(event);
                }, CENTER_ID, LOGGER);
    }
}
