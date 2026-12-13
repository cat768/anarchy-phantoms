package com.anarchyphantoms.phantomcontrol;

import com.djrapitops.plan.extension.NotReadyException;
import com.djrapitops.plan.extension.extractor.ExtensionExtractor;
import com.djrapitops.plan.extension.table.Table;
import com.djrapitops.plan.extension.table.TableColumnFormat;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class AnarchyPhantomsDataExtensionTest {

    private static final UUID SERVER = UUID.fromString("00000000-0000-0000-0000-00000000000a");
    private static final UUID ALICE = UUID.fromString("11111111-1111-1111-1111-111111111111");
    private static final UUID OFFLINE = UUID.fromString("33333333-3333-3333-3333-333333333333");

    /** The build "running" in these tests. */
    private static final String BUILD = "abc1234";

    private FakePlanDatabase database;
    private PlanStatsRepository repository;
    private final AtomicReference<PlanStatsRepository> ready = new AtomicReference<>();
    private AnarchyPhantomsDataExtension extension;

    @BeforeEach
    void setUp() throws Exception {
        database = new FakePlanDatabase();
        repository = new PlanStatsRepository(database.newService(SERVER), SERVER, BUILD, false);
        repository.initializeSchema();
        ready.set(repository);
        extension = new AnarchyPhantomsDataExtension(ready::get, new PhantomStatsTracker(null));
    }

    @AfterEach
    void tearDown() throws Exception {
        database.close();
    }

    /** Plan runs exactly this validation when the extension is registered, and refuses or warns on any problem. */
    @Test
    void passesPlansOwnRegistrationValidation() {
        assertDoesNotThrow(() -> new ExtensionExtractor(extension).validateAnnotations());
    }

    @Test
    void notReadyStorageMakesPlanKeepItsPreviousValues() {
        ready.set(null);

        assertThrows(NotReadyException.class, () -> extension.phantomsSpawnedNearby(ALICE));
        assertThrows(NotReadyException.class, extension::totalPhantomsSpawned);
        assertThrows(NotReadyException.class, () -> extension.recentPhantomActivity(ALICE));
        assertThrows(NotReadyException.class, extension::serverRecentPhantomActivity);
        assertThrows(NotReadyException.class, extension::serverRecentPluginErrors);
        assertThrows(NotReadyException.class, extension::totalPluginErrors);
        assertDoesNotThrow(() -> extension.phantomsActiveNearby(ALICE), "The live figure doesn't need storage");
    }

    @Test
    void playerValuesComeFromTheLifetimeTotals() {
        repository.writeBatch(List.of(
                event(PhantomEvent.Type.SPAWN_SUCCESS, ALICE, "Alice", 1_000),
                event(PhantomEvent.Type.SPAWN_SUCCESS, ALICE, "Alice", 4_000),
                event(PhantomEvent.Type.LOCATION_PICK_MISS, ALICE, "Alice", 5_000)));

        assertEquals(2, extension.phantomsSpawnedNearby(ALICE));
        assertEquals(1, extension.endSpawnLocationMisses(ALICE));
        assertTrue(extension.hasHadPhantomsNearby(ALICE));
        assertEquals(1_000, extension.firstPhantomNearbyAt(ALICE));
        assertEquals(4_000, extension.lastPhantomNearbyAt(ALICE));
        assertFalse(extension.hasProvokedAPhantom(ALICE), "Hides the provocation dates");
    }

    @Test
    void ratesAreHiddenUntilTheSpawnerHasTried() {
        assertFalse(extension.hasSpawnAttempts());

        repository.writeBatch(List.of(
                event(PhantomEvent.Type.SPAWN_SUCCESS, ALICE, "Alice", 1),
                event(PhantomEvent.Type.SPAWN_SUCCESS, ALICE, "Alice", 2),
                event(PhantomEvent.Type.SPAWN_SUCCESS, ALICE, "Alice", 3),
                event(PhantomEvent.Type.SPAWN_VETOED, null, null, 4),
                event(PhantomEvent.Type.LOCATION_PICK_MISS, ALICE, "Alice", 5)));
        // Bypass the short cache so the new totals are read.
        extension = new AnarchyPhantomsDataExtension(ready::get, new PhantomStatsTracker(null));

        assertTrue(extension.hasSpawnAttempts());
        assertEquals(0.75, extension.endSpawnerSuccessRate(), 1e-9);
        assertEquals(0.2, extension.locationPickMissRate(), 1e-9);
        assertEquals(3, extension.totalPhantomsSpawned());
        assertEquals(1, extension.totalVetoedSpawns());
    }

    @Test
    void theServerTableShowsNamesDatesAndTheLoggingBuild() {
        database.knownNames.put(OFFLINE, "OfflineOllie");
        repository.writeBatch(List.of(
                PhantomEvent.builder(PhantomEvent.Type.SPAWN_SUCCESS).player(ALICE, "Alice").atMillis(1_000)
                        .location("world_the_end", 4, 70, -8).surface("END_STONE").roll(0.0425).build("abc1234", true),
                event(PhantomEvent.Type.PROVOCATION_EXPIRED, OFFLINE, null, 2_000),
                event(PhantomEvent.Type.SPAWN_VETOED, null, null, 3_000)));

        Table table = extension.serverRecentPhantomActivity();

        assertEquals(TableColumnFormat.DATE_SECOND, table.getTableColumnFormats()[0]);
        List<Object[]> rows = table.getRows();
        assertEquals(3, rows.size());
        assertEquals(3_000L, rows.get(0)[0], "Newest first, as epoch millis for Plan to format");
        assertEquals("-", rows.get(0)[1], "A veto has no player");
        assertEquals("OfflineOllie", rows.get(1)[1], "Name looked up from Plan when it wasn't known at the time");
        assertEquals("Calmed down", rows.get(1)[2]);
        assertEquals("Alice", rows.get(2)[1]);
        assertEquals("world_the_end 4, 70, -8", rows.get(2)[3]);
        assertEquals("END_STONE | roll 0.043 | build abc1234*", rows.get(2)[4]);
    }

    @Test
    void thePlayerTableListsOnlyThatPlayersEvents() {
        repository.writeBatch(List.of(
                event(PhantomEvent.Type.PROVOCATION, ALICE, "Alice", 1_000),
                event(PhantomEvent.Type.SPAWN_VETOED, null, null, 2_000)));

        List<Object[]> rows = extension.recentPhantomActivity(ALICE).getRows();

        assertEquals(1, rows.size());
        assertEquals("Provoked", rows.get(0)[1]);
    }

    @Test
    void pluginProblemsGetTheirOwnTableAndCounts() {
        assertFalse(extension.hasLoggedPluginProblems(), "The Plugin Errors table stays hidden until there's been one");

        repository.writeBatch(List.of(
                event(PhantomEvent.Type.SPAWN_SUCCESS, ALICE, "Alice", 1_000),
                PhantomEvent.builder(PhantomEvent.Type.PLUGIN_WARNING).atMillis(2_000)
                        .cause("Unknown material in allowed-surface-blocks: STONEE").build("abc1234", false),
                PhantomEvent.builder(PhantomEvent.Type.PLUGIN_ERROR).atMillis(3_000)
                        .cause("Something broke | IllegalStateException: boom").build("def5678", true)));
        extension = new AnarchyPhantomsDataExtension(ready::get, new PhantomStatsTracker(null));

        assertTrue(extension.hasLoggedPluginProblems());
        assertEquals(1, extension.totalPluginWarnings());
        assertEquals(1, extension.totalPluginErrors());

        List<Object[]> problems = extension.serverRecentPluginErrors().getRows();
        assertEquals(2, problems.size());
        assertEquals(3_000L, problems.get(0)[0]);
        assertEquals("Error", problems.get(0)[1]);
        assertEquals("Something broke | IllegalStateException: boom", problems.get(0)[2]);
        assertEquals("def5678*", problems.get(0)[3]);
        assertEquals("Warning", problems.get(1)[1]);

        List<Object[]> activity = extension.serverRecentPhantomActivity().getRows();
        assertEquals(1, activity.size(), "Only phantom activity in the activity table");
    }

    private static PhantomEvent event(PhantomEvent.Type type, UUID player, String name, long at) {
        return PhantomEvent.builder(type).player(player, name).atMillis(at)
                .location("world_the_end", 0, 70, 0).build("abc1234", false);
    }
}
