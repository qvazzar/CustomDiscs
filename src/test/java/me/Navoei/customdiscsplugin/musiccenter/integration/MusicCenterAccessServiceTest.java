package me.Navoei.customdiscsplugin.musiccenter.integration;

import me.Navoei.customdiscsplugin.integration.MusicCenterAccessService;

import org.bukkit.Location;
import org.bukkit.entity.Player;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.logging.Level;
import java.util.logging.Logger;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

class MusicCenterAccessServiceTest {

    private static final Logger QUIET_LOGGER = Logger.getAnonymousLogger();

    static {
        QUIET_LOGGER.setUseParentHandlers(false);
        QUIET_LOGGER.setLevel(Level.OFF);
    }

    private final Player player = mock(Player.class);
    private final Location location = mock(Location.class);

    MusicCenterAccessServiceTest() {
        when(player.getUniqueId()).thenReturn(UUID.fromString("00000000-0000-0000-0000-000000000001"));
    }

    @Test
    void check_noActiveProviders_allows() {
        MusicCenterAccessService service = new MusicCenterAccessService(QUIET_LOGGER, List.of());

        MusicCenterAccessService.Decision decision = service.check(player, location);

        assertTrue(decision.allowed());
        assertTrue(decision.deniedProviders().isEmpty());
        assertTrue(decision.failedProviders().isEmpty());
    }

    @Test
    void check_allProvidersAllow_allows() {
        MusicCenterAccessService service = new MusicCenterAccessService(QUIET_LOGGER, List.of(
                new MusicCenterAccessService.Provider("Towny", (p, l) -> true, true),
                new MusicCenterAccessService.Provider("WorldGuard", (p, l) -> true, true)));

        MusicCenterAccessService.Decision decision = service.check(player, location);

        assertTrue(decision.allowed());
        assertTrue(decision.deniedProviders().isEmpty());
        assertTrue(decision.failedProviders().isEmpty());
    }

    @Test
    void check_oneProviderDenies_evaluatesEveryProviderIndependently() {
        List<String> evaluated = new ArrayList<>();
        MusicCenterAccessService service = new MusicCenterAccessService(QUIET_LOGGER, List.of(
                new MusicCenterAccessService.Provider("Towny", (p, l) -> {
                    evaluated.add("Towny");
                    return false;
                }, true),
                new MusicCenterAccessService.Provider("WorldGuard", (p, l) -> {
                    evaluated.add("WorldGuard");
                    return true;
                }, true)));

        MusicCenterAccessService.Decision decision = service.check(player, location);

        assertFalse(decision.allowed());
        assertEquals(List.of("Towny"), decision.deniedProviders());
        assertTrue(decision.failedProviders().isEmpty());
        assertEquals(List.of("Towny", "WorldGuard"), evaluated);
    }

    @Test
    void check_providerNotReady_deniesAndStillEvaluatesOthers() {
        List<String> evaluated = new ArrayList<>();
        MusicCenterAccessService service = new MusicCenterAccessService(QUIET_LOGGER, List.of(
                new MusicCenterAccessService.Provider("Towny", null, false),
                new MusicCenterAccessService.Provider("WorldGuard", (p, l) -> {
                    evaluated.add("WorldGuard");
                    return true;
                }, true)));

        MusicCenterAccessService.Decision decision = service.check(player, location);

        assertFalse(decision.allowed());
        assertEquals(List.of("Towny"), decision.failedProviders());
        assertTrue(decision.deniedProviders().isEmpty());
        assertEquals(List.of("WorldGuard"), evaluated);
    }

    @Test
    void check_providerThrows_deniesAndStillEvaluatesOthers() {
        List<String> evaluated = new ArrayList<>();
        MusicCenterAccessService service = new MusicCenterAccessService(QUIET_LOGGER, List.of(
                new MusicCenterAccessService.Provider("Towny", (p, l) -> {
                    evaluated.add("Towny");
                    throw new IllegalStateException("provider failed");
                }, true),
                new MusicCenterAccessService.Provider("WorldGuard", (p, l) -> {
                    evaluated.add("WorldGuard");
                    return true;
                }, true)));

        MusicCenterAccessService.Decision decision = service.check(player, location);

        assertFalse(decision.allowed());
        assertEquals(List.of("Towny"), decision.failedProviders());
        assertEquals(List.of("Towny", "WorldGuard"), evaluated);
    }
}
