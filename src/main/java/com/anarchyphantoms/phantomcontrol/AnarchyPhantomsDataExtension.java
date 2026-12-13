package com.anarchyphantoms.phantomcontrol;

import com.djrapitops.plan.extension.CallEvents;
import com.djrapitops.plan.extension.DataExtension;
import com.djrapitops.plan.extension.FormatType;
import com.djrapitops.plan.extension.NotReadyException;
import com.djrapitops.plan.extension.annotation.BooleanProvider;
import com.djrapitops.plan.extension.annotation.Conditional;
import com.djrapitops.plan.extension.annotation.InvalidateMethod;
import com.djrapitops.plan.extension.annotation.NumberProvider;
import com.djrapitops.plan.extension.annotation.PercentageProvider;
import com.djrapitops.plan.extension.annotation.PluginInfo;
import com.djrapitops.plan.extension.annotation.TableProvider;
import com.djrapitops.plan.extension.icon.Color;
import com.djrapitops.plan.extension.icon.Family;
import com.djrapitops.plan.extension.icon.Icon;
import com.djrapitops.plan.extension.table.Table;
import com.djrapitops.plan.extension.table.TableColumnFormat;

import java.util.HashMap;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.Supplier;

/**
 * The "AnarchyPhantoms" section of Plan's web panel, on each player's page and
 * on the server page. Registered by {@link PlanHook}.
 *
 * <p>Numbers come from the lifetime totals in Plan's database (see
 * {@link PlanStatsRepository}); the recent-activity tables come from the
 * event log. Plan calls these methods on its own background threads, so the
 * blocking reads are fine here.
 *
 * <p><b>While storage isn't ready</b> (still starting, or Plan mid-reload),
 * every database-backed method throws {@link NotReadyException}. Plan then
 * skips the update and keeps showing the last values, instead of overwriting
 * real history with zeros or empty tables.
 *
 * <p><b>Presentation choices:</b>
 * <ul>
 *   <li>Timestamps are returned as epoch millis with a date format, so Plan
 *       shows them in each viewer's own time zone and date style.</li>
 *   <li>Timestamps that have no value yet, and success/miss rates with no
 *       attempts yet, are hidden (via conditions) rather than shown as
 *       "Never" or a meaningless 100%.</li>
 *   <li>Tables show player names and use Plan's date column format.</li>
 *   <li>The plugin's own logged warnings/errors get their own server table
 *       (hidden until there's been one), so they never push phantom activity
 *       out of the recent-activity table.</li>
 * </ul>
 *
 * <p>Plan stores each provider's values under its method name. Methods from
 * the previous version whose type or layout changed were renamed, and the old
 * names are listed in {@link InvalidateMethod} so Plan deletes their stale
 * values instead of showing them forever.
 */
@PluginInfo(
        name = "AnarchyPhantoms",
        iconName = "wind",
        iconFamily = Family.SOLID,
        color = Color.LIGHT_BLUE
)
@InvalidateMethod.Multiple({
        @InvalidateMethod("firstPhantomNearby"),
        @InvalidateMethod("lastPhantomNearby"),
        @InvalidateMethod("firstProvocation"),
        @InvalidateMethod("lastProvocation"),
        @InvalidateMethod("recentActivity"),
        @InvalidateMethod("serverRecentActivity"),
        @InvalidateMethod("serverRecentActivityBuild")
})
public final class AnarchyPhantomsDataExtension implements DataExtension {

    /**
     * Plan calls every provider separately, back to back, for one update.
     * Caching the totals this briefly turns that into one database lookup
     * per update without ever showing noticeably old numbers.
     */
    private static final long CACHE_MILLIS = 5_000L;

    private final Supplier<PlanStatsRepository> repository;
    private final PhantomStatsTracker liveStats;

    private final Map<UUID, Cached<PlanStatsRepository.PlayerTotals>> playerCache = new ConcurrentHashMap<>();
    private volatile Cached<PlanStatsRepository.ServerTotals> serverCache;

    /**
     * @param repository returns the storage to read from, or null while it isn't ready.
     * @param liveStats  source of the live "phantoms active nearby" figure.
     */
    AnarchyPhantomsDataExtension(Supplier<PlanStatsRepository> repository, PhantomStatsTracker liveStats) {
        this.repository = repository;
        this.liveStats = liveStats;
    }

    @Override
    public CallEvents[] callExtensionMethodsOn() {
        return new CallEvents[]{
                CallEvents.PLAYER_JOIN,
                CallEvents.PLAYER_LEAVE,
                CallEvents.PLAYER_PERIODICAL,
                CallEvents.SERVER_EXTENSION_REGISTER,
                CallEvents.SERVER_PERIODICAL
        };
    }

    // ---- Player page ----

    @NumberProvider(
            text = "Phantoms Spawned Nearby",
            description = "Phantoms the End-spawner has spawned near this player",
            iconName = "cloud",
            iconColor = Color.LIGHT_BLUE,
            priority = 100,
            showInPlayerTable = true
    )
    public long phantomsSpawnedNearby(UUID playerUUID) {
        return playerTotals(playerUUID).spawnedNearby();
    }

    @NumberProvider(
            text = "Phantoms Provoked",
            description = "Phantoms this player turned hostile by hitting them (first hit only)",
            iconName = "bolt",
            iconColor = Color.RED,
            priority = 90,
            showInPlayerTable = true
    )
    public long phantomsProvoked(UUID playerUUID) {
        return playerTotals(playerUUID).provocations();
    }

    @NumberProvider(
            text = "Phantoms Active Nearby",
            description = "Phantoms within spawn-check range of this player at the last check (0 when not in The End)",
            iconName = "circle-nodes",
            iconColor = Color.LIGHT_BLUE,
            priority = 80
    )
    public long phantomsActiveNearby(UUID playerUUID) {
        return liveStats.getActivePhantomsNear(playerUUID);
    }

    @NumberProvider(
            text = "End-Spawn Location Misses",
            description = "Spawn attempts near this player that found no allowed surface block (common on thin bridges and void-heavy islands)",
            iconName = "triangle-exclamation",
            iconColor = Color.YELLOW,
            priority = 75,
            showInPlayerTable = true
    )
    public long endSpawnLocationMisses(UUID playerUUID) {
        return playerTotals(playerUUID).locationMisses();
    }

    /** Hidden condition: only show the "phantom nearby" dates once there is one. */
    @BooleanProvider(
            text = "Has Had Phantoms Nearby",
            conditionName = "hasHadPhantomsNearby",
            hidden = true
    )
    public boolean hasHadPhantomsNearby(UUID playerUUID) {
        return playerTotals(playerUUID).spawnedNearby() > 0;
    }

    @NumberProvider(
            text = "First Phantom Nearby",
            description = "When the End-spawner first spawned a phantom near this player",
            iconName = "hourglass-start",
            iconColor = Color.LIGHT_BLUE,
            priority = 60,
            format = FormatType.DATE_YEAR
    )
    @Conditional("hasHadPhantomsNearby")
    public long firstPhantomNearbyAt(UUID playerUUID) {
        return playerTotals(playerUUID).firstSpawnedAt();
    }

    @NumberProvider(
            text = "Last Phantom Nearby",
            description = "When the End-spawner most recently spawned a phantom near this player",
            iconName = "hourglass-end",
            iconColor = Color.LIGHT_BLUE,
            priority = 55,
            format = FormatType.DATE_YEAR
    )
    @Conditional("hasHadPhantomsNearby")
    public long lastPhantomNearbyAt(UUID playerUUID) {
        return playerTotals(playerUUID).lastSpawnedAt();
    }

    /** Shown (Yes/No), and also the condition for the provocation dates. */
    @BooleanProvider(
            text = "Has Provoked a Phantom",
            description = "Whether this player has ever provoked a phantom",
            conditionName = "hasProvokedAPhantom",
            iconName = "skull",
            iconColor = Color.RED,
            priority = 50
    )
    public boolean hasProvokedAPhantom(UUID playerUUID) {
        return playerTotals(playerUUID).provocations() > 0;
    }

    @NumberProvider(
            text = "First Provocation",
            description = "When this player first provoked a phantom",
            iconName = "hourglass-start",
            iconColor = Color.RED,
            priority = 45,
            format = FormatType.DATE_YEAR
    )
    @Conditional("hasProvokedAPhantom")
    public long firstProvocationAt(UUID playerUUID) {
        return playerTotals(playerUUID).firstProvokedAt();
    }

    @NumberProvider(
            text = "Last Provocation",
            description = "When this player most recently provoked a phantom",
            iconName = "hourglass-end",
            iconColor = Color.RED,
            priority = 40,
            format = FormatType.DATE_YEAR
    )
    @Conditional("hasProvokedAPhantom")
    public long lastProvocationAt(UUID playerUUID) {
        return playerTotals(playerUUID).lastProvokedAt();
    }

    /** Player tables are limited to 4 columns by Plan. */
    @TableProvider(tableColor = Color.LIGHT_BLUE)
    public Table recentPhantomActivity(UUID playerUUID) {
        Table.Factory table = Table.builder()
                .columnOne("When", Icon.called("clock").of(Family.SOLID).build())
                .columnOneFormat(TableColumnFormat.DATE_SECOND)
                .columnTwo("Event", Icon.called("wind").of(Family.SOLID).build())
                .columnThree("Where", Icon.called("location-dot").of(Family.SOLID).build())
                .columnFour("Details", Icon.called("circle-info").of(Family.SOLID).build());

        for (PhantomEvent event : ready().loadRecentEventsForPlayer(playerUUID, PlanStatsRepository.PLAYER_TIMELINE_LIMIT)) {
            table.addRow(event.atMillis(), eventLabel(event.type()), formatLocation(event), formatDetails(event));
        }
        return table.build();
    }

    // ---- Server page ----

    @NumberProvider(
            text = "Phantoms Spawned",
            description = "Phantoms the End-spawner has spawned on this server",
            iconName = "cloud",
            iconColor = Color.LIGHT_BLUE,
            priority = 100
    )
    public long totalPhantomsSpawned() {
        return serverTotals().spawns();
    }

    @NumberProvider(
            text = "Phantoms Provoked",
            description = "Phantoms turned hostile by players on this server",
            iconName = "bolt",
            iconColor = Color.RED,
            priority = 90
    )
    public long totalProvocations() {
        return serverTotals().provocations();
    }

    @NumberProvider(
            text = "Vetoed Spawns",
            description = "Spawn attempts that reached world.spawn() but were cancelled (surface/dimension checks or another plugin)",
            iconName = "ban",
            iconColor = Color.RED,
            priority = 80
    )
    public long totalVetoedSpawns() {
        return serverTotals().vetoed();
    }

    @NumberProvider(
            text = "Location Pick Misses",
            description = "Spawn attempts that found no allowed surface block, so never reached world.spawn()",
            iconName = "triangle-exclamation",
            iconColor = Color.YELLOW,
            priority = 75
    )
    public long totalLocationPickMisses() {
        return serverTotals().locationMisses();
    }

    /** Hidden condition: rates are meaningless (0/0) until the spawner has tried at least once. */
    @BooleanProvider(
            text = "Has Spawn Attempts",
            conditionName = "hasSpawnAttempts",
            hidden = true
    )
    public boolean hasSpawnAttempts() {
        PlanStatsRepository.ServerTotals totals = serverTotals();
        return totals.spawns() + totals.vetoed() + totals.locationMisses() > 0;
    }

    @PercentageProvider(
            text = "End-Spawner Success Rate",
            description = "Share of spawns that reached world.spawn() and produced a live phantom instead of being vetoed",
            iconName = "chart-line",
            iconColor = Color.LIGHT_BLUE,
            priority = 70
    )
    @Conditional("hasSpawnAttempts")
    public double endSpawnerSuccessRate() {
        PlanStatsRepository.ServerTotals totals = serverTotals();
        return ratio(totals.spawns(), totals.spawns() + totals.vetoed());
    }

    @PercentageProvider(
            text = "Location Pick Miss Rate",
            description = "Share of spawn attempts that found nowhere to spawn. If high, check allowed-surface-blocks for this map",
            iconName = "chart-line",
            iconColor = Color.YELLOW,
            priority = 65
    )
    @Conditional("hasSpawnAttempts")
    public double locationPickMissRate() {
        PlanStatsRepository.ServerTotals totals = serverTotals();
        return ratio(totals.locationMisses(), totals.locationMisses() + totals.spawns() + totals.vetoed());
    }

    @NumberProvider(
            text = "Phantoms Calmed Down",
            description = "Provoked phantoms whose provocation window ran out, so they went passive again",
            iconName = "dove",
            iconColor = Color.GREEN,
            priority = 60
    )
    public long totalCalmedDown() {
        return serverTotals().calmedDown();
    }

    @NumberProvider(
            text = "Plugin Warnings Logged",
            description = "Warnings AnarchyPhantoms has written to the server log (stored while plan-integration.log-errors is on)",
            iconName = "triangle-exclamation",
            iconColor = Color.AMBER,
            priority = 20
    )
    public long totalPluginWarnings() {
        return serverTotals().pluginWarnings();
    }

    @NumberProvider(
            text = "Plugin Errors Logged",
            description = "Severe errors AnarchyPhantoms has written to the server log (stored while plan-integration.log-errors is on)",
            iconName = "circle-exclamation",
            iconColor = Color.RED,
            priority = 15
    )
    public long totalPluginErrors() {
        return serverTotals().pluginErrors();
    }

    /** Hidden condition: the Plugin Errors table only appears once something has been logged. */
    @BooleanProvider(
            text = "Has Logged Plugin Problems",
            conditionName = "hasLoggedPluginProblems",
            hidden = true
    )
    public boolean hasLoggedPluginProblems() {
        PlanStatsRepository.ServerTotals totals = serverTotals();
        return totals.pluginWarnings() + totals.pluginErrors() > 0;
    }

    /**
     * The plugin's own recent warnings and errors, each with the build that
     * logged it (look it up with /ap git info &lt;hash&gt;).
     */
    @TableProvider(tableColor = Color.RED)
    @Conditional("hasLoggedPluginProblems")
    public Table serverRecentPluginErrors() {
        Table.Factory table = Table.builder()
                .columnOne("When", Icon.called("clock").of(Family.SOLID).build())
                .columnOneFormat(TableColumnFormat.DATE_SECOND)
                .columnTwo("Level", Icon.called("triangle-exclamation").of(Family.SOLID).build())
                .columnThree("Message", Icon.called("message").of(Family.SOLID).build())
                .columnFour("Build", Icon.called("code-commit").of(Family.SOLID).build());

        for (PhantomEvent event : ready().loadRecentPluginProblems(PlanStatsRepository.PLUGIN_PROBLEM_TIMELINE_LIMIT)) {
            table.addRow(event.atMillis(), eventLabel(event.type()),
                    event.causeLabel() != null ? event.causeLabel() : "-", formatBuild(event));
        }
        return table.build();
    }

    /** Server tables get 5 columns, so this one adds who was involved. */
    @TableProvider(tableColor = Color.LIGHT_BLUE)
    public Table serverRecentPhantomActivity() {
        Table.Factory table = Table.builder()
                .columnOne("When", Icon.called("clock").of(Family.SOLID).build())
                .columnOneFormat(TableColumnFormat.DATE_SECOND)
                .columnTwo("Player", Icon.called("user").of(Family.SOLID).build())
                .columnThree("Event", Icon.called("wind").of(Family.SOLID).build())
                .columnFour("Where", Icon.called("location-dot").of(Family.SOLID).build())
                .columnFive("Details", Icon.called("circle-info").of(Family.SOLID).build());

        PlanStatsRepository storage = ready();
        Map<UUID, String> namesFromPlan = new HashMap<>();
        for (PhantomEvent event : storage.loadRecentServerEvents(PlanStatsRepository.SERVER_TIMELINE_LIMIT)) {
            table.addRow(event.atMillis(), playerLabel(event, storage, namesFromPlan), eventLabel(event.type()),
                    formatLocation(event), formatDetails(event));
        }
        return table.build();
    }

    // ---- Helpers ----

    private PlanStatsRepository ready() {
        PlanStatsRepository storage = repository.get();
        if (storage == null) {
            throw new NotReadyException();
        }
        return storage;
    }

    private PlanStatsRepository.PlayerTotals playerTotals(UUID playerUUID) {
        PlanStatsRepository storage = ready();
        long now = System.currentTimeMillis();
        Cached<PlanStatsRepository.PlayerTotals> cached = playerCache.get(playerUUID);
        if (cached != null && cached.isFresh(now, storage)) {
            return cached.value();
        }
        PlanStatsRepository.PlayerTotals totals = storage.loadPlayerTotals(playerUUID);
        // Keep this map small: drop expired entries whenever we add one.
        playerCache.values().removeIf(entry -> !entry.isFresh(now, storage));
        playerCache.put(playerUUID, new Cached<>(totals, now, storage));
        return totals;
    }

    private PlanStatsRepository.ServerTotals serverTotals() {
        PlanStatsRepository storage = ready();
        long now = System.currentTimeMillis();
        Cached<PlanStatsRepository.ServerTotals> cached = serverCache;
        if (cached != null && cached.isFresh(now, storage)) {
            return cached.value();
        }
        PlanStatsRepository.ServerTotals totals = storage.loadServerTotals();
        serverCache = new Cached<>(totals, now, storage);
        return totals;
    }

    /** A cached value is only reused for the same repository (a Plan reload swaps it) and for CACHE_MILLIS. */
    private record Cached<T>(T value, long loadedAt, PlanStatsRepository source) {
        boolean isFresh(long now, PlanStatsRepository current) {
            return source == current && now - loadedAt < CACHE_MILLIS;
        }
    }

    private static double ratio(long part, long whole) {
        return whole <= 0 ? 0.0 : part / (double) whole;
    }

    static String eventLabel(PhantomEvent.Type type) {
        return switch (type) {
            case SPAWN_SUCCESS -> "Spawned nearby";
            case SPAWN_VETOED -> "Spawn vetoed";
            case LOCATION_PICK_MISS -> "No spawn spot";
            case PROVOCATION -> "Provoked";
            case PROVOCATION_EXPIRED -> "Calmed down";
            case PLUGIN_WARNING -> "Warning";
            case PLUGIN_ERROR -> "Error";
        };
    }

    /** "world_the_end 120, 64, -30", or "-" if the event has no location. */
    static String formatLocation(PhantomEvent event) {
        if (event.worldName() == null || event.x() == null || event.y() == null || event.z() == null) {
            return "-";
        }
        return event.worldName() + " " + event.x() + ", " + event.y() + ", " + event.z();
    }

    /**
     * Surface, chance roll and plugin build, e.g. "END_STONE | roll 0.042 | build a1b2c3d".
     * The build hash ties each row to the exact plugin version that logged
     * it ("*" means that build had uncommitted changes); look it up with
     * /ap git info &lt;hash&gt;.
     */
    static String formatDetails(PhantomEvent event) {
        StringBuilder details = new StringBuilder();
        if (event.surfaceMaterial() != null) {
            details.append(event.surfaceMaterial()).append(" | ");
        }
        if (event.rollValue() != null) {
            details.append("roll ").append(String.format(Locale.ROOT, "%.3f", event.rollValue())).append(" | ");
        }
        details.append("build ").append(formatBuild(event));
        return details.toString();
    }

    /** "a1b2c3d", with "*" if that build had uncommitted changes. */
    static String formatBuild(PhantomEvent event) {
        String hash = event.gitCommitAbbrev() != null ? event.gitCommitAbbrev() : "unknown";
        return event.gitDirty() ? hash + "*" : hash;
    }

    /**
     * The name stored with the event; for events logged while the player was
     * offline, Plan's own record of their name (looked up once per table).
     */
    private static String playerLabel(PhantomEvent event, PlanStatsRepository storage, Map<UUID, String> namesFromPlan) {
        if (event.playerName() != null) {
            return event.playerName();
        }
        UUID playerId = event.playerId();
        if (playerId == null) {
            return "-";
        }
        return namesFromPlan.computeIfAbsent(playerId, id -> {
            Optional<String> name = storage.lookupPlayerName(id);
            return name.orElse(id.toString().substring(0, 8));
        });
    }
}
