package com.anarchyphantoms.phantomcontrol;

import org.bukkit.Location;
import org.junit.jupiter.api.Test;
import org.mockbukkit.mockbukkit.entity.PlayerMock;

import java.util.ArrayList;
import java.util.List;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * {@link PhantomStatsTracker} turns gameplay calls into {@link PhantomEvent}s.
 * These tests check each event carries the right data, and that the tracker
 * can never break gameplay.
 */
class PhantomStatsTrackerTest extends PluginTestBase {

    static final class RecordingSink implements PhantomStatsTracker.StatsPersistenceSink {
        final List<PhantomEvent> events = new ArrayList<>();

        @Override
        public void onEvent(PhantomEvent event) {
            events.add(event);
        }
    }

    private PhantomStatsTracker trackerWith(RecordingSink sink) {
        PhantomStatsTracker tracker = new PhantomStatsTracker(plugin.getBuildInfo());
        tracker.setPersistenceSink(sink);
        return tracker;
    }

    @Test
    void aSpawnIsLoggedAgainstTheNearbyPlayerWithFullContext() {
        RecordingSink sink = new RecordingSink();
        PlayerMock player = server.addPlayer();

        trackerWith(sink).recordEndSpawnerSuccess(player, new Location(endWorld, 10.7, 80, -3.2), "END_STONE",
                "End-spawner near player " + player.getName(), 0.123456);

        PhantomEvent event = sink.events.get(0);
        assertEquals(PhantomEvent.Type.SPAWN_SUCCESS, event.type());
        assertEquals(player.getUniqueId(), event.playerId());
        assertEquals(player.getName(), event.playerName());
        assertEquals(endWorld.getName(), event.worldName());
        assertEquals(10, event.x());
        assertEquals(80, event.y());
        assertEquals(-4, event.z(), "Block coordinates, not rounded doubles");
        assertEquals("END_STONE", event.surfaceMaterial());
        assertEquals(0.123456, event.rollValue(), 1e-9);
        assertTrue(event.atMillis() > 0);
    }

    @Test
    void aVetoIsNotBlamedOnTheNearbyPlayer() {
        RecordingSink sink = new RecordingSink();

        trackerWith(sink).recordEndSpawnerVetoed(new Location(endWorld, 0, 70, 0), "End-spawner near player Steve", 0.05);

        PhantomEvent event = sink.events.get(0);
        assertEquals(PhantomEvent.Type.SPAWN_VETOED, event.type());
        assertNull(event.playerId());
        assertEquals("End-spawner near player Steve", event.causeLabel());
    }

    @Test
    void aLocationMissIsLoggedAtThePlayersPosition() {
        RecordingSink sink = new RecordingSink();
        PlayerMock player = server.addPlayer();
        player.setLocation(new Location(endWorld, 5, 90, 6));

        trackerWith(sink).recordLocationPickMiss(player);

        PhantomEvent event = sink.events.get(0);
        assertEquals(PhantomEvent.Type.LOCATION_PICK_MISS, event.type());
        assertEquals(player.getUniqueId(), event.playerId());
        assertEquals(90, event.y());
        assertNull(event.rollValue());
    }

    @Test
    void aProvocationAndItsCalmDownAreBothLoggedAgainstTheProvoker() {
        RecordingSink sink = new RecordingSink();
        PhantomStatsTracker tracker = trackerWith(sink);
        PlayerMock attacker = server.addPlayer();
        Location at = new Location(endWorld, 1, 75, 1);

        tracker.recordProvocation(attacker, at, "attacked by player " + attacker.getName());
        tracker.recordProvocationExpired(at, "provocation window expired", attacker.getUniqueId(), null);

        assertEquals(PhantomEvent.Type.PROVOCATION, sink.events.get(0).type());
        assertEquals(attacker.getUniqueId(), sink.events.get(0).playerId());
        assertEquals(PhantomEvent.Type.PROVOCATION_EXPIRED, sink.events.get(1).type());
        assertEquals(attacker.getUniqueId(), sink.events.get(1).playerId());
        assertNull(sink.events.get(1).playerName(), "An offline provoker's name is looked up from Plan later");
    }

    @Test
    void everyEventIsStampedWithTheRunningBuild() {
        RecordingSink sink = new RecordingSink();
        PlayerMock player = server.addPlayer();

        trackerWith(sink).recordProvocation(player, new Location(endWorld, 0, 70, 0), "cause");

        assertEquals(plugin.getBuildInfo().getCommitAbbrev(), sink.events.get(0).gitCommitAbbrev());
        assertNotNull(sink.events.get(0).gitCommitAbbrev());
    }

    @Test
    void aBrokenSinkNeverBreaksGameplay() {
        PhantomStatsTracker tracker = new PhantomStatsTracker(plugin.getBuildInfo());
        tracker.setPersistenceSink(event -> {
            throw new IllegalStateException("database exploded");
        });
        PlayerMock player = server.addPlayer();

        assertDoesNotThrow(() -> tracker.recordProvocation(player, new Location(endWorld, 0, 70, 0), "cause"));
    }

    @Test
    void withoutASinkNothingIsRecordedAndNothingFails() {
        PhantomStatsTracker tracker = new PhantomStatsTracker(plugin.getBuildInfo());
        PlayerMock player = server.addPlayer();

        assertDoesNotThrow(() -> tracker.recordEndSpawnerSuccess(player, new Location(endWorld, 0, 70, 0), "END_STONE", "cause", 0.1));
    }

    @Test
    void clearingTheSinkStopsDelivery() {
        RecordingSink sink = new RecordingSink();
        PhantomStatsTracker tracker = trackerWith(sink);
        tracker.setPersistenceSink(null);

        tracker.recordEndSpawnerVetoed(new Location(endWorld, 0, 70, 0), "cause", 0.1);

        assertTrue(sink.events.isEmpty());
    }

    @Test
    void activeNearbyIsALiveFigureThatClears() {
        PhantomStatsTracker tracker = new PhantomStatsTracker(plugin.getBuildInfo());
        PlayerMock player = server.addPlayer();

        assertEquals(0L, tracker.getActivePhantomsNear(player.getUniqueId()));
        tracker.reportActiveNearby(player, 3);
        assertEquals(3L, tracker.getActivePhantomsNear(player.getUniqueId()));
        tracker.clearActiveNearby(player.getUniqueId());
        assertEquals(0L, tracker.getActivePhantomsNear(player.getUniqueId()));
        assertEquals(0L, tracker.getActivePhantomsNear(UUID.randomUUID()));
    }

    @Test
    void quittingClearsTheActiveNearbyFigure() {
        PlayerMock player = server.addPlayer();
        plugin.getStatsTracker().reportActiveNearby(player, 2);

        player.disconnect();

        assertEquals(0L, plugin.getStatsTracker().getActivePhantomsNear(player.getUniqueId()));
    }
}
