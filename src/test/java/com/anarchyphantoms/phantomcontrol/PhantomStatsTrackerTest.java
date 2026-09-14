package com.anarchyphantoms.phantomcontrol;

import org.bukkit.Location;
import org.bukkit.Material;
import org.junit.jupiter.api.Test;
import org.mockbukkit.mockbukkit.entity.PlayerMock;

import java.util.ArrayList;
import java.util.List;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Unit coverage for {@link PhantomStatsTracker} in isolation from any real
 * Plan/database dependency - a fake {@link PhantomStatsTracker.StatsPersistenceSink}
 * captures dispatched {@link PhantomEvent}s in a plain list, exactly the way
 * PlanStatsRepository would receive them in production, without needing a
 * live Plan installation or database at all. This is the layer that changed
 * the most in the event-log rewrite (see PlanStatsRepository's class
 * javadoc), so it's the layer most worth pinning down with direct tests
 * rather than relying solely on PhantomEndSpawnerTest's end-to-end coverage.
 */
class PhantomStatsTrackerTest extends PluginTestBase {

    /** Captures every event dispatched to it, in order, without touching a real database. */
    private static final class RecordingSink implements PhantomStatsTracker.StatsPersistenceSink {
        final List<PhantomEvent> events = new ArrayList<>();

        @Override
        public void onEvent(PhantomEvent event) {
            events.add(event);
        }
    }

    private PhantomStatsTracker newTracker() {
        return new PhantomStatsTracker(plugin.getBuildInfo());
    }

    @Test
    void freshTrackerReportsZeroForAnUnseenPlayer() {
        PhantomStatsTracker tracker = newTracker();
        UUID randomPlayer = UUID.randomUUID();

        assertEquals(0L, tracker.getPhantomsSpawnedNear(randomPlayer));
        assertEquals(0L, tracker.getProvocationsBy(randomPlayer));
        assertEquals(0L, tracker.getLocationPickMissesFor(randomPlayer));
        assertEquals(0L, tracker.getActivePhantomsNear(randomPlayer));
        assertEquals(0L, tracker.getFirstSpawnedNearbyMillis(randomPlayer));
        assertEquals(0L, tracker.getLastProvocationMillis(randomPlayer));
    }

    @Test
    void recordEndSpawnerSuccessIncrementsBothPlayerAndServerCounters() {
        PhantomStatsTracker tracker = newTracker();
        PlayerMock player = server.addPlayer();
        Location loc = new Location(endWorld, 10, 80, 10);

        tracker.recordEndSpawnerSuccess(player, loc, "END_STONE", "End-spawner near player " + player.getName(), 0.05);

        assertEquals(1L, tracker.getPhantomsSpawnedNear(player.getUniqueId()));
        assertEquals(1L, tracker.getTotalEndSpawnerSpawns());
        assertTrue(tracker.getFirstSpawnedNearbyMillis(player.getUniqueId()) > 0L,
                "First-spawned timestamp must be set after a successful spawn record");
        assertEquals(tracker.getFirstSpawnedNearbyMillis(player.getUniqueId()),
                tracker.getLastSpawnedNearbyMillis(player.getUniqueId()),
                "First and last spawned timestamps must match after exactly one recorded spawn");
    }

    @Test
    void firstSpawnedNearbyMillisDoesNotMoveOnSubsequentSpawns() {
        PhantomStatsTracker tracker = newTracker();
        PlayerMock player = server.addPlayer();
        Location loc = new Location(endWorld, 10, 80, 10);

        tracker.recordEndSpawnerSuccess(player, loc, "END_STONE", "cause", 0.05);
        long firstTimestamp = tracker.getFirstSpawnedNearbyMillis(player.getUniqueId());

        tracker.recordEndSpawnerSuccess(player, loc, "END_STONE", "cause", 0.05);

        assertEquals(firstTimestamp, tracker.getFirstSpawnedNearbyMillis(player.getUniqueId()),
                "First-spawned timestamp must only ever be set once (compareAndSet semantics), not overwritten by later spawns");
        assertEquals(2L, tracker.getPhantomsSpawnedNear(player.getUniqueId()));
    }

    @Test
    void recordEndSpawnerVetoedIncrementsServerTotalButNotAnyPlayerCounter() {
        // A veto has no single attributable player - see PhantomEvent's
        // javadoc - so it must never be attributed to the player whose
        // presence triggered the attempt.
        PhantomStatsTracker tracker = newTracker();
        PlayerMock player = server.addPlayer();
        Location loc = new Location(endWorld, 10, 80, 10);

        tracker.recordEndSpawnerVetoed(loc, "End-spawner near player " + player.getName(), 0.05);

        assertEquals(1L, tracker.getTotalEndSpawnerVetoedSpawns());
        assertEquals(0L, tracker.getPhantomsSpawnedNear(player.getUniqueId()),
                "A vetoed spawn must never increment the triggering player's own spawned-nearby counter");
    }

    @Test
    void recordProvocationIncrementsPlayerAndServerCountersAndTimestamps() {
        PhantomStatsTracker tracker = newTracker();
        PlayerMock attacker = server.addPlayer();
        Location loc = new Location(endWorld, 10, 80, 10);

        tracker.recordProvocation(attacker, loc, "attacked by player " + attacker.getName());

        assertEquals(1L, tracker.getProvocationsBy(attacker.getUniqueId()));
        assertEquals(1L, tracker.getTotalProvocations());
        assertTrue(tracker.getFirstProvocationMillis(attacker.getUniqueId()) > 0L);
        assertEquals(tracker.getFirstProvocationMillis(attacker.getUniqueId()),
                tracker.getLastProvocationMillis(attacker.getUniqueId()));
    }

    @Test
    void recordLocationPickMissIncrementsPlayerAndServerCounters() {
        PhantomStatsTracker tracker = newTracker();
        PlayerMock player = server.addPlayer();
        player.setLocation(new Location(endWorld, 10, 80, 10));

        tracker.recordLocationPickMiss(player);

        assertEquals(1L, tracker.getLocationPickMissesFor(player.getUniqueId()));
        assertEquals(1L, tracker.getTotalLocationPickMisses());
    }

    @Test
    void endSpawnerSuccessRateReflectsSuccessesAndVetoesOnly() {
        PhantomStatsTracker tracker = newTracker();
        PlayerMock player = server.addPlayer();
        Location loc = new Location(endWorld, 10, 80, 10);

        assertEquals(1.0, tracker.getEndSpawnerSuccessRate(), 0.0001,
                "With no attempts at all, success rate must read as 100% (nothing has gone wrong yet), not 0%");

        tracker.recordEndSpawnerSuccess(player, loc, "END_STONE", "cause", 0.05);
        tracker.recordEndSpawnerSuccess(player, loc, "END_STONE", "cause", 0.05);
        tracker.recordEndSpawnerVetoed(loc, "cause", 0.05);

        assertEquals(2.0 / 3.0, tracker.getEndSpawnerSuccessRate(), 0.0001,
                "2 successes out of 3 total attempts (2 success + 1 veto) must be a 2/3 success rate");
    }

    @Test
    void locationPickMissRateExcludesVetoedSpawnsFromItsDenominator() {
        // getLocationPickMissRate's denominator is successes + misses (both
        // increment totalLocationPickAttempts), deliberately NOT vetoed
        // spawns - a veto still reached world.spawn(), so it's not a
        // location-pick miss at all. This is the distinction the miss-rate
        // stat exists to preserve - see recordLocationPickMiss's javadoc.
        PhantomStatsTracker tracker = newTracker();
        PlayerMock player = server.addPlayer();
        player.setLocation(new Location(endWorld, 10, 80, 10));
        Location loc = new Location(endWorld, 10, 80, 10);

        tracker.recordEndSpawnerSuccess(player, loc, "END_STONE", "cause", 0.05);
        tracker.recordLocationPickMiss(player);
        tracker.recordEndSpawnerVetoed(loc, "cause", 0.05);

        // Denominator should be success(1) + miss(1) = 2, not 3.
        assertEquals(0.5, tracker.getLocationPickMissRate(), 0.0001,
                "Miss rate denominator must be successes + misses only, excluding vetoed spawns");
    }

    @Test
    void reportActiveNearbyUpdatesTheLiveSnapshotOnly() {
        PhantomStatsTracker tracker = newTracker();
        PlayerMock player = server.addPlayer();

        tracker.reportActiveNearby(player, 3);

        assertEquals(3L, tracker.getActivePhantomsNear(player.getUniqueId()));
    }

    @Test
    void restorePlayerCountersHydratesAllFieldsWithoutReDispatching() {
        PhantomStatsTracker tracker = newTracker();
        RecordingSink sink = new RecordingSink();
        tracker.setPersistenceSink(sink);
        UUID playerId = UUID.randomUUID();

        tracker.restorePlayerCounters(playerId, new PhantomStatsTracker.PersistedPlayerCounters(
                5L, 3L, 2L, 0L, 1000L, 2000L, 1500L, 2500L, 1800L
        ));

        assertEquals(5L, tracker.getPhantomsSpawnedNear(playerId));
        assertEquals(3L, tracker.getProvocationsBy(playerId));
        assertEquals(2L, tracker.getLocationPickMissesFor(playerId));
        assertEquals(1000L, tracker.getFirstSpawnedNearbyMillis(playerId));
        assertEquals(2000L, tracker.getLastSpawnedNearbyMillis(playerId));
        assertEquals(1500L, tracker.getFirstProvocationMillis(playerId));
        assertEquals(2500L, tracker.getLastProvocationMillis(playerId));
        assertTrue(sink.events.isEmpty(), "Restoring persisted counters at startup must not re-dispatch them as new events");
    }

    @Test
    void restoreServerTotalsHydratesEveryTotal() {
        PhantomStatsTracker tracker = newTracker();

        tracker.restoreServerTotals(new PhantomStatsTracker.PersistedServerTotals(10L, 4L, 6L, 3L, 13L));

        assertEquals(10L, tracker.getTotalEndSpawnerSpawns());
        assertEquals(4L, tracker.getTotalEndSpawnerVetoedSpawns());
        assertEquals(6L, tracker.getTotalProvocations());
        assertEquals(3L, tracker.getTotalLocationPickMisses());
    }

    @Test
    void everyRecordedEventCarriesTheCurrentBuildsGitCommit() {
        // The whole point of stamping every row (not just once per session)
        // is so any individual logged event traces back to exactly which
        // build produced it - see PhantomEvent's javadoc.
        PhantomStatsTracker tracker = newTracker();
        RecordingSink sink = new RecordingSink();
        tracker.setPersistenceSink(sink);
        PlayerMock player = server.addPlayer();
        Location loc = new Location(endWorld, 10, 80, 10);

        tracker.recordEndSpawnerSuccess(player, loc, "END_STONE", "cause", 0.05);
        tracker.recordProvocation(player, loc, "cause");
        tracker.recordLocationPickMiss(player);

        assertEquals(3, sink.events.size());
        for (PhantomEvent event : sink.events) {
            assertNotNull(event.gitCommitAbbrev(), "Every dispatched event must carry a git commit hash, even if it's the 'unknown' fallback");
        }
    }

    @Test
    void noPersistenceSinkMeansNoDispatchButCountersStillWork() {
        // Mirrors production behavior when Plan isn't installed at all
        // (PlanHook never calls setPersistenceSink) - the tracker must
        // keep working purely in-memory with no persistence sink wired up
        // and no exception thrown.
        PhantomStatsTracker tracker = newTracker();
        PlayerMock player = server.addPlayer();
        Location loc = new Location(endWorld, 10, 80, 10);

        tracker.recordEndSpawnerSuccess(player, loc, "END_STONE", "cause", 0.05);

        assertEquals(1L, tracker.getPhantomsSpawnedNear(player.getUniqueId()));
    }

    @Test
    void spawnedEventCarriesRollValueButExpiredEventDoesNot() {
        PhantomStatsTracker tracker = newTracker();
        RecordingSink sink = new RecordingSink();
        tracker.setPersistenceSink(sink);
        PlayerMock player = server.addPlayer();
        Location loc = new Location(endWorld, 10, 80, 10);

        tracker.recordEndSpawnerSuccess(player, loc, "END_STONE", "cause", 0.123456);
        tracker.recordProvocationExpired(loc, "provocation window expired");

        PhantomEvent spawnEvent = sink.events.get(0);
        PhantomEvent expiredEvent = sink.events.get(1);

        assertNotNull(spawnEvent.rollValue(), "A spawn success event must carry the roll that triggered it");
        assertEquals(0.123456, spawnEvent.rollValue(), 0.000001);
        assertNull(expiredEvent.rollValue(), "A provocation-expired event has no associated roll");
        assertEquals(PhantomEvent.Type.SPAWN_SUCCESS, spawnEvent.type());
        assertEquals(PhantomEvent.Type.PROVOCATION_EXPIRED, expiredEvent.type());
    }

    @Test
    void setPersistenceSinkNullClearsAnExistingSink() {
        PhantomStatsTracker tracker = newTracker();
        RecordingSink sink = new RecordingSink();
        tracker.setPersistenceSink(sink);
        PlayerMock player = server.addPlayer();
        Location loc = new Location(endWorld, 10, 80, 10);

        tracker.setPersistenceSink(null);
        tracker.recordEndSpawnerSuccess(player, loc, "END_STONE", "cause", 0.05);

        assertTrue(sink.events.isEmpty(), "Clearing the persistence sink must stop further dispatch to the old sink");
        assertEquals(1L, tracker.getPhantomsSpawnedNear(player.getUniqueId()),
                "In-memory counters must keep working even with no persistence sink wired up");
    }
}
