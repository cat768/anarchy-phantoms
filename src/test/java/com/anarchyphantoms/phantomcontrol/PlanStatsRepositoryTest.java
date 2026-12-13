package com.anarchyphantoms.phantomcontrol;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Runs {@link PlanStatsRepository}'s real SQL against real SQLite (Plan's
 * default database), through {@link FakePlanDatabase}, which behaves like
 * Plan's Query API, failure quirks included.
 */
class PlanStatsRepositoryTest {

    private static final UUID SERVER = UUID.fromString("00000000-0000-0000-0000-00000000000a");
    private static final UUID OTHER_SERVER = UUID.fromString("00000000-0000-0000-0000-00000000000b");
    private static final UUID ALICE = UUID.fromString("11111111-1111-1111-1111-111111111111");
    private static final UUID BOB = UUID.fromString("22222222-2222-2222-2222-222222222222");

    /** The build "running" in these tests. */
    private static final String BUILD = "abc1234";

    private FakePlanDatabase database;
    private PlanStatsRepository repository;

    @BeforeEach
    void setUp() throws Exception {
        database = new FakePlanDatabase();
        repository = new PlanStatsRepository(database.newService(SERVER), SERVER, BUILD, false);
    }

    @AfterEach
    void tearDown() throws Exception {
        database.close();
    }

    private static PhantomEvent event(PhantomEvent.Type type, UUID player, long at) {
        return PhantomEvent.builder(type)
                .player(player, player == ALICE ? "Alice" : player == BOB ? "Bob" : null)
                .atMillis(at)
                .location("world_the_end", 10, 70, -20)
                .surface(type == PhantomEvent.Type.SPAWN_SUCCESS ? "END_STONE" : null)
                .build("abc1234", false);
    }

    @Test
    void freshInstallCreatesTheSchema() {
        PlanStatsRepository.SchemaReport report = repository.initializeSchema();

        assertTrue(report.createdEventLog());
        assertFalse(report.migratedLegacyLog());
        assertEquals(0, report.playersWithTotals());
        assertEquals(PlanStatsRepository.ServerTotals.NONE, repository.loadServerTotals());
        assertTrue(database.planErrors.isEmpty(), "Setup must not make Plan log errors: " + database.planErrors);
    }

    @Test
    void restartingRunsNoFailingStatements() {
        repository.initializeSchema();
        int writesOnFirstStart = ((FakePlanDatabase.Service) repository.queryService()).executeCalls;

        PlanStatsRepository.SchemaReport second = new PlanStatsRepository(database.newService(SERVER), SERVER, BUILD, false).initializeSchema();

        // The old version re-ran CREATE INDEX on every start and let it fail,
        // which Plan logs as an ERROR each time.
        assertTrue(database.planErrors.isEmpty(), "A normal restart must not make Plan log errors: " + database.planErrors);
        assertFalse(second.createdEventLog());
        assertFalse(second.rebuiltTotals());
        assertTrue(writesOnFirstStart > 1);
    }

    @Test
    void aBatchUpdatesTheLogAndTheLifetimeTotalsTogether() {
        repository.initializeSchema();

        repository.writeBatch(List.of(
                event(PhantomEvent.Type.SPAWN_SUCCESS, ALICE, 1_000),
                event(PhantomEvent.Type.SPAWN_SUCCESS, ALICE, 3_000),
                event(PhantomEvent.Type.PROVOCATION, ALICE, 2_000),
                event(PhantomEvent.Type.LOCATION_PICK_MISS, BOB, 4_000),
                event(PhantomEvent.Type.SPAWN_VETOED, null, 5_000),
                event(PhantomEvent.Type.PROVOCATION_EXPIRED, ALICE, 6_000)));

        PlanStatsRepository.PlayerTotals alice = repository.loadPlayerTotals(ALICE);
        assertEquals(new PlanStatsRepository.PlayerTotals(2, 1, 0, 1_000, 3_000, 2_000, 2_000), alice);
        assertEquals(1, repository.loadPlayerTotals(BOB).locationMisses());
        assertEquals(PlanStatsRepository.PlayerTotals.NONE, repository.loadPlayerTotals(UUID.randomUUID()));

        assertEquals(new PlanStatsRepository.ServerTotals(2, 1, 1, 1, 1, 0, 0), repository.loadServerTotals());
        assertTrue(database.planErrors.isEmpty(), database.planErrors.toString());
    }

    @Test
    void totalsAccumulateAcrossBatchesKeepingTheEarliestFirstAndLatestLast() {
        repository.initializeSchema();

        repository.writeBatch(List.of(event(PhantomEvent.Type.SPAWN_SUCCESS, ALICE, 5_000)));
        // Arrives later but happened earlier (e.g. a retried batch).
        repository.writeBatch(List.of(event(PhantomEvent.Type.SPAWN_SUCCESS, ALICE, 1_000)));
        repository.writeBatch(List.of(event(PhantomEvent.Type.SPAWN_SUCCESS, ALICE, 9_000)));

        PlanStatsRepository.PlayerTotals alice = repository.loadPlayerTotals(ALICE);
        assertEquals(3, alice.spawnedNearby());
        assertEquals(1_000, alice.firstSpawnedAt());
        assertEquals(9_000, alice.lastSpawnedAt());
        assertEquals(0, alice.firstProvokedAt(), "Never provoked reads as 0");
    }

    @Test
    void recentEventsComeBackNewestFirstWithEveryField() {
        repository.initializeSchema();
        PhantomEvent spawn = PhantomEvent.builder(PhantomEvent.Type.SPAWN_SUCCESS)
                .player(ALICE, "Alice").atMillis(2_000).location("world_the_end", 1, 2, 3)
                .surface("CHORUS_PLANT").cause("End-spawner near player Alice").roll(0.0425)
                .build("deadbee", true);
        repository.writeBatch(List.of(event(PhantomEvent.Type.PROVOCATION, ALICE, 1_000), spawn,
                event(PhantomEvent.Type.SPAWN_VETOED, null, 3_000)));

        List<PhantomEvent> alices = repository.loadRecentEventsForPlayer(ALICE, 10);
        assertEquals(2, alices.size());
        assertEquals(spawn, alices.get(0), "Every field must round-trip through the database");
        assertEquals(PhantomEvent.Type.PROVOCATION, alices.get(1).type());

        List<PhantomEvent> server = repository.loadRecentServerEvents(2);
        assertEquals(2, server.size(), "The limit is respected");
        assertEquals(PhantomEvent.Type.SPAWN_VETOED, server.get(0).type());
        assertNull(server.get(0).playerId());
    }

    @Test
    void aFailedBatchLeavesNothingBehind() throws Exception {
        repository.initializeSchema();
        // Make the last statement of the transaction fail, after the events
        // and player totals were already written within it.
        database.run("DROP TABLE " + PlanStatsRepository.SERVER_TOTALS);

        assertThrows(IllegalStateException.class, () ->
                repository.writeBatch(List.of(event(PhantomEvent.Type.SPAWN_SUCCESS, ALICE, 1_000))));

        // Plan doesn't roll back in this case; if the plugin didn't either,
        // the next successful write would commit these half-written rows.
        database.run("CREATE TABLE unrelated (x int)");
        assertEquals(0, database.count("SELECT COUNT(*) FROM " + PlanStatsRepository.EVENTS));
        assertEquals(0, database.count("SELECT COUNT(*) FROM " + PlanStatsRepository.PLAYER_TOTALS));
    }

    @Test
    void theVersionOneEventLogIsUpgradedInPlace() throws Exception {
        // Exactly what the previous plugin version created.
        database.run("CREATE TABLE IF NOT EXISTS ap_phantom_events (id INTEGER PRIMARY KEY AUTOINCREMENT,"
                        + "event_type varchar(32) NOT NULL,uuid varchar(36),at_millis bigint NOT NULL,world_name varchar(64),"
                        + "x int,y int,z int,surface_material varchar(64),cause_label varchar(255),roll_value double,"
                        + "git_commit varchar(40) NOT NULL DEFAULT 'unknown',git_dirty boolean NOT NULL DEFAULT false)",
                "CREATE INDEX idx_ap_events_uuid_time ON ap_phantom_events (uuid, at_millis)",
                "CREATE INDEX idx_ap_events_type_time ON ap_phantom_events (event_type, at_millis)",
                "INSERT INTO ap_phantom_events (event_type, uuid, at_millis, git_commit) VALUES ('SPAWN_SUCCESS', '" + ALICE + "', 100, 'old1234')",
                "INSERT INTO ap_phantom_events (event_type, uuid, at_millis, git_commit) VALUES ('SPAWN_SUCCESS', '" + ALICE + "', 300, 'old1234')",
                "INSERT INTO ap_phantom_events (event_type, uuid, at_millis, git_commit) VALUES ('PROVOCATION', '" + ALICE + "', 200, 'old1234')",
                "INSERT INTO ap_phantom_events (event_type, uuid, at_millis, git_commit) VALUES ('LOCATION_PICK_MISS', '" + BOB + "', 400, 'old1234')",
                "INSERT INTO ap_phantom_events (event_type, uuid, at_millis, git_commit) VALUES ('SPAWN_VETOED', NULL, 500, 'old1234ffffeeee')",
                "INSERT INTO ap_phantom_events (event_type, uuid, at_millis, git_commit) VALUES ('PROVOCATION_EXPIRED', NULL, 600, 'old1234')");

        PlanStatsRepository.SchemaReport report = repository.initializeSchema();

        assertTrue(report.migratedLegacyLog());
        assertEquals(6, report.legacyRowsClaimed());
        assertTrue(report.rebuiltTotals());
        assertEquals(2, report.playersWithTotals());
        assertEquals(new PlanStatsRepository.PlayerTotals(2, 1, 0, 100, 300, 200, 200), repository.loadPlayerTotals(ALICE));
        assertEquals(new PlanStatsRepository.ServerTotals(2, 1, 1, 1, 1, 0, 0), repository.loadServerTotals());
        assertEquals(6, repository.loadRecentServerEvents(50).size(), "Old events stay readable");
        assertEveryRowHasASevenCharacterHash();
        assertEquals(1, database.count("SELECT COUNT(*) FROM " + PlanStatsRepository.EVENTS + " WHERE git_commit = 'old1234'"
                + " AND event_type = 'SPAWN_VETOED'"), "An over-long legacy hash is trimmed to 7, keeping its prefix");
        assertEquals(1, database.count("SELECT COUNT(*) FROM " + PlanStatsRepository.SERVER_TOTALS + " WHERE git_commit = ?", BUILD),
                "Rebuilt totals are stamped with the build that rebuilt them");
        assertTrue(database.planErrors.isEmpty(), database.planErrors.toString());

        // New events add on top of the migrated history.
        repository.writeBatch(List.of(event(PhantomEvent.Type.SPAWN_SUCCESS, ALICE, 700)));
        assertEquals(3, repository.loadPlayerTotals(ALICE).spawnedNearby());
        assertEquals(700, repository.loadPlayerTotals(ALICE).lastSpawnedAt());

        // And the upgrade doesn't run twice.
        PlanStatsRepository.SchemaReport again = new PlanStatsRepository(database.newService(SERVER), SERVER, BUILD, false).initializeSchema();
        assertFalse(again.migratedLegacyLog());
        assertFalse(again.rebuiltTotals());
        assertEquals(3, repository.loadPlayerTotals(ALICE).spawnedNearby());
    }

    @Test
    void serversSharingOneDatabaseKeepSeparateStats() {
        PlanStatsRepository other = new PlanStatsRepository(database.newService(OTHER_SERVER), OTHER_SERVER, BUILD, false);
        repository.initializeSchema();
        other.initializeSchema();

        repository.writeBatch(List.of(event(PhantomEvent.Type.SPAWN_SUCCESS, ALICE, 1_000)));
        other.writeBatch(List.of(event(PhantomEvent.Type.PROVOCATION, ALICE, 2_000),
                event(PhantomEvent.Type.PROVOCATION, ALICE, 3_000)));

        assertEquals(1, repository.loadPlayerTotals(ALICE).spawnedNearby());
        assertEquals(0, repository.loadPlayerTotals(ALICE).provocations());
        assertEquals(2, other.loadPlayerTotals(ALICE).provocations());
        assertEquals(1, repository.loadServerTotals().spawns());
        assertEquals(0, other.loadServerTotals().spawns());
        assertEquals(1, repository.loadRecentServerEvents(50).size());
    }

    @Test
    void retentionPrunesOldEventsButKeepsLifetimeTotals() {
        repository.initializeSchema();
        repository.writeBatch(List.of(event(PhantomEvent.Type.SPAWN_SUCCESS, ALICE, 1_000),
                event(PhantomEvent.Type.SPAWN_SUCCESS, ALICE, 9_000)));

        assertEquals(1, repository.pruneEventsOlderThan(5_000));

        assertEquals(1, repository.countStoredEvents());
        assertEquals(2, repository.loadPlayerTotals(ALICE).spawnedNearby());
        assertEquals(1_000, repository.loadPlayerTotals(ALICE).firstSpawnedAt());
    }

    @Test
    void planRemovingAPlayerRemovesOnlyTheirRows() throws Exception {
        repository.initializeSchema();
        repository.writeBatch(List.of(event(PhantomEvent.Type.SPAWN_SUCCESS, ALICE, 1_000),
                event(PhantomEvent.Type.SPAWN_SUCCESS, BOB, 2_000)));

        repository.deletePlayerAsync(ALICE);
        database.awaitQueuedWrites();

        assertEquals(PlanStatsRepository.PlayerTotals.NONE, repository.loadPlayerTotals(ALICE));
        assertTrue(repository.loadRecentEventsForPlayer(ALICE, 10).isEmpty());
        assertEquals(1, repository.loadPlayerTotals(BOB).spawnedNearby());
        assertTrue(database.planErrors.isEmpty(), database.planErrors.toString());
    }

    @Test
    void planClearingItsDatabaseClearsOursAndWeStartFresh() throws Exception {
        repository.initializeSchema();
        repository.writeBatch(List.of(event(PhantomEvent.Type.SPAWN_SUCCESS, ALICE, 1_000)));

        repository.deleteEverythingAsync();
        database.awaitQueuedWrites();

        assertEquals(0, repository.countStoredEvents());
        assertEquals(PlanStatsRepository.ServerTotals.NONE, repository.loadServerTotals());
        assertTrue(new PlanStatsRepository(database.newService(SERVER), SERVER, BUILD, false).initializeSchema().rebuiltTotals());
        assertTrue(database.planErrors.isEmpty(), database.planErrors.toString());
    }

    @Test
    void longTextIsTruncatedToFitItsColumn() {
        repository.initializeSchema();
        String longCause = "x".repeat(400);
        PhantomEvent event = PhantomEvent.builder(PhantomEvent.Type.PROVOCATION)
                .player(ALICE, "Alice").atMillis(1).cause(longCause).build("abc1234", false);

        repository.writeBatch(List.of(event));

        assertEquals(255, repository.loadRecentEventsForPlayer(ALICE, 1).get(0).causeLabel().length());
    }

    // ---- The plugin's own warnings and errors ----

    private static PhantomEvent problem(PhantomEvent.Type type, String message, long at) {
        return PhantomEvent.builder(type).atMillis(at).cause(message).build("abc1234", false);
    }

    @Test
    void pluginProblemsAreCountedAndKeptOutOfTheActivityTimeline() {
        repository.initializeSchema();
        repository.writeBatch(List.of(
                event(PhantomEvent.Type.SPAWN_SUCCESS, ALICE, 1_000),
                problem(PhantomEvent.Type.PLUGIN_WARNING, "Unknown material in allowed-surface-blocks: STONEE", 2_000),
                problem(PhantomEvent.Type.PLUGIN_ERROR, "Something broke | IllegalStateException: boom", 3_000),
                problem(PhantomEvent.Type.PLUGIN_WARNING, "Again", 4_000)));

        assertEquals(new PlanStatsRepository.ServerTotals(1, 0, 0, 0, 0, 2, 1), repository.loadServerTotals());
        assertEquals(PlanStatsRepository.PlayerTotals.NONE.provocations(), repository.loadPlayerTotals(ALICE).provocations());

        List<PhantomEvent> activity = repository.loadRecentServerEvents(50);
        assertEquals(1, activity.size(), "Plugin problems must not crowd phantom activity out of its table");
        assertEquals(PhantomEvent.Type.SPAWN_SUCCESS, activity.get(0).type());

        List<PhantomEvent> problems = repository.loadRecentPluginProblems(50);
        assertEquals(3, problems.size());
        assertEquals("Again", problems.get(0).causeLabel(), "Newest first");
        assertEquals(PhantomEvent.Type.PLUGIN_ERROR, problems.get(1).type());
        assertNull(problems.get(1).playerId());
        assertEquals("abc1234", problems.get(1).gitCommitAbbrev(), "Stamped with the build that logged it");
        assertTrue(database.planErrors.isEmpty(), database.planErrors.toString());
    }

    @Test
    void rebuiltTotalsIncludePluginProblems() throws Exception {
        repository.initializeSchema();
        repository.writeBatch(List.of(
                problem(PhantomEvent.Type.PLUGIN_WARNING, "w", 1_000),
                problem(PhantomEvent.Type.PLUGIN_ERROR, "e", 2_000)));
        database.run("DELETE FROM " + PlanStatsRepository.SERVER_TOTALS);

        assertTrue(new PlanStatsRepository(database.newService(SERVER), SERVER, BUILD, false).initializeSchema().rebuiltTotals());

        assertEquals(new PlanStatsRepository.ServerTotals(0, 0, 0, 0, 0, 1, 1), repository.loadServerTotals());
    }

    @Test
    void anExistingTotalsTableGainsTheProblemCountersKeepingItsNumbers() throws Exception {
        // The server totals table exactly as the previous release created it.
        database.run("CREATE TABLE " + PlanStatsRepository.SERVER_TOTALS + " (server_uuid varchar(36) NOT NULL PRIMARY KEY,"
                        + "spawns bigint NOT NULL DEFAULT 0,vetoed bigint NOT NULL DEFAULT 0,provocations bigint NOT NULL DEFAULT 0,"
                        + "location_misses bigint NOT NULL DEFAULT 0,calmed_down bigint NOT NULL DEFAULT 0,"
                        + "git_commit varchar(40) NOT NULL DEFAULT 'unknown',git_dirty boolean NOT NULL DEFAULT false)",
                "INSERT INTO " + PlanStatsRepository.SERVER_TOTALS + " VALUES ('" + SERVER + "', 7, 6, 5, 4, 3, 'old1234', 0)");

        PlanStatsRepository.SchemaReport report = repository.initializeSchema();

        assertFalse(report.rebuiltTotals(), "The existing totals are kept, not rebuilt from the (empty) event log");
        assertEquals(new PlanStatsRepository.ServerTotals(7, 6, 5, 4, 3, 0, 0), repository.loadServerTotals());
        repository.writeBatch(List.of(problem(PhantomEvent.Type.PLUGIN_ERROR, "e", 1_000)));
        assertEquals(new PlanStatsRepository.ServerTotals(7, 6, 5, 4, 3, 0, 1), repository.loadServerTotals());
        assertTrue(database.planErrors.isEmpty(), database.planErrors.toString());
    }

    // ---- Every row carries the 7-character build hash ----

    private void assertEveryRowHasASevenCharacterHash() throws Exception {
        for (String table : List.of(PlanStatsRepository.EVENTS, PlanStatsRepository.PLAYER_TOTALS, PlanStatsRepository.SERVER_TOTALS)) {
            assertTrue(database.count("SELECT COUNT(*) FROM " + table) > 0, table + " should have rows to check");
            assertEquals(0, database.count("SELECT COUNT(*) FROM " + table
                    + " WHERE git_commit IS NULL OR LENGTH(git_commit) <> 7"), table + " has a row without a 7-character hash");
        }
    }

    @Test
    void everyRowInEveryTableCarriesASevenCharacterBuildHash() throws Exception {
        repository.initializeSchema();

        repository.writeBatch(List.of(
                event(PhantomEvent.Type.SPAWN_SUCCESS, ALICE, 1_000),
                event(PhantomEvent.Type.SPAWN_VETOED, null, 2_000),
                // However long the hash handed in, 7 characters are stored.
                PhantomEvent.builder(PhantomEvent.Type.PROVOCATION).player(BOB, "Bob").atMillis(3_000)
                        .build("0123456789ABCDEF0123456789abcdef01234567", false),
                PhantomEvent.builder(PhantomEvent.Type.LOCATION_PICK_MISS).player(BOB, "Bob").atMillis(4_000)
                        .build(null, false)));

        assertEveryRowHasASevenCharacterHash();
        assertEquals(1, database.count("SELECT COUNT(*) FROM " + PlanStatsRepository.EVENTS + " WHERE git_commit = '0123456'"));
        assertEquals(1, database.count("SELECT COUNT(*) FROM " + PlanStatsRepository.EVENTS + " WHERE git_commit = 'unknown'"));
    }

    @Test
    void totalsRowsShowTheBuildThatLastUpdatedThem() throws Exception {
        repository.initializeSchema();
        repository.writeBatch(List.of(event(PhantomEvent.Type.SPAWN_SUCCESS, ALICE, 1_000)));

        // A newer (dirty) build takes over.
        repository.writeBatch(List.of(PhantomEvent.builder(PhantomEvent.Type.SPAWN_SUCCESS).player(ALICE, "Alice")
                .atMillis(2_000).build("fff9999", true)));

        assertEquals(1, database.count("SELECT COUNT(*) FROM " + PlanStatsRepository.PLAYER_TOTALS
                + " WHERE uuid = ? AND git_commit = 'fff9999' AND git_dirty = 1", ALICE.toString()));
        assertEquals(1, database.count("SELECT COUNT(*) FROM " + PlanStatsRepository.SERVER_TOTALS
                + " WHERE git_commit = 'fff9999' AND git_dirty = 1"));
        assertEquals(1, database.count("SELECT COUNT(*) FROM " + PlanStatsRepository.EVENTS + " WHERE git_commit = 'abc1234'"),
                "Each event keeps the build that logged it");
        assertEquals(2, repository.loadPlayerTotals(ALICE).spawnedNearby());
    }

    @Test
    void buildHashesAreNormalizedToSevenCharacters() {
        assertEquals("0123456", BuildInfo.toShortHash("0123456789ABCDEF0123456789abcdef01234567"));
        assertEquals("a1b2c3d", BuildInfo.toShortHash("a1b2c3d"));
        assertEquals("unknown", BuildInfo.toShortHash(null));
        assertEquals("unknown", BuildInfo.toShortHash("  "));
        assertEquals(7, "unknown".length(), "The fallback also fits the 7-character rule");
    }
}
