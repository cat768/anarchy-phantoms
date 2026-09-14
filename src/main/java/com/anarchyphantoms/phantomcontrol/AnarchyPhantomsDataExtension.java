package com.anarchyphantoms.phantomcontrol;

import com.djrapitops.plan.extension.CallEvents;
import com.djrapitops.plan.extension.DataExtension;
import com.djrapitops.plan.extension.annotation.BooleanProvider;
import com.djrapitops.plan.extension.annotation.NumberProvider;
import com.djrapitops.plan.extension.annotation.PercentageProvider;
import com.djrapitops.plan.extension.annotation.PluginInfo;
import com.djrapitops.plan.extension.annotation.StringProvider;
import com.djrapitops.plan.extension.annotation.TableProvider;
import com.djrapitops.plan.extension.icon.Color;
import com.djrapitops.plan.extension.icon.Family;
import com.djrapitops.plan.extension.icon.Icon;
import com.djrapitops.plan.extension.table.Table;

import java.time.Instant;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.util.List;
import java.util.UUID;

/**
 * Supplies AnarchyPhantoms' activity stats to Plan Player Analytics, so they
 * show up in Plan's "Plugins" overview (both the server-wide page and each
 * individual player's page) without needing Plan installed to run this
 * plugin at all - see PlanHook for how/when this actually gets registered.
 *
 * Deliberately excludes every class in com.djrapitops.plan.* from anywhere
 * else in the codebase (see PlanHook's class javadoc for why).
 *
 * Number/Boolean/Percentage providers below read from PhantomStatsTracker -
 * a plain in-memory aggregator fed by the plugin's existing listeners
 * (PhantomEndSpawner, PhantomBehaviorListener) at the same points they
 * already produce debug output. The @TableProvider methods (the "recent
 * activity" timelines) instead read directly from PlanStatsRepository,
 * since they need actual per-event rows - exact coordinates, cause labels,
 * git commit hashes - that the tracker's running counters never kept
 * around; only the event log itself (see PlanStatsRepository/PhantomEvent)
 * has that detail. repository is nullable: if Plan's Query API wasn't
 * available at hookIntoPlan() time (see PlanHook#setUpPersistence),
 * PlanHook still registers this extension so the counter-based stats keep
 * working, just with the timeline tables reporting "no data" instead of
 * throwing.
 */
@PluginInfo(
        name = "AnarchyPhantoms",
        iconName = "wind",
        iconFamily = Family.SOLID,
        color = Color.LIGHT_BLUE
)
public final class AnarchyPhantomsDataExtension implements DataExtension {

    /**
     * Formatter for every timestamp shown by this extension, both the
     * plain @StringProvider summary fields and the Time column in the
     * @TableProvider timelines below. Plan's own player-page UI already
     * timestamps events it knows about natively, but these values come from
     * this plugin's own tracker/event log, not Plan's session data, so they
     * need to be formatted here rather than relying on Plan to do it.
     * UTC is used rather than the server's local zone since Plan's web UI
     * is typically viewed by admins in arbitrary time zones and Plan itself
     * generally reports in UTC/browser-local rather than server-local time -
     * matching that convention avoids a display that silently disagrees
     * with the rest of the page.
     *
     * The table-timestamp format is deliberately shorter than the summary
     * one (no year, no "UTC" suffix) to help stay under the 50-character
     * table-cell limit once combined with the other columns in a row - see
     * this class's table-building methods below.
     */
    private static final DateTimeFormatter TIMESTAMP_FORMAT =
            DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm").withZone(ZoneId.of("UTC"));
    private static final DateTimeFormatter TABLE_TIMESTAMP_FORMAT =
            DateTimeFormatter.ofPattern("MM-dd HH:mm:ss").withZone(ZoneId.of("UTC"));

    private final PhantomStatsTracker stats;
    private final PlanStatsRepository repository;

    AnarchyPhantomsDataExtension(PhantomStatsTracker stats, PlanStatsRepository repository) {
        this.stats = stats;
        this.repository = repository;
    }

    /** Formats an epoch-millis timestamp for display, or "Never" if it's the tracker's 0L "no data yet" sentinel. */
    private static String formatTimestamp(long epochMillis) {
        if (epochMillis <= 0L) {
            return "Never";
        }
        return TIMESTAMP_FORMAT.format(Instant.ofEpochMilli(epochMillis)) + " UTC";
    }

    /**
     * Player-scoped methods are cheap counter reads (no I/O, no blocking),
     * so refreshing on join/leave/periodically all match what these numbers
     * are meant to reflect: "how has this player interacted with phantoms
     * over time". Server-scoped methods use the same set for the same
     * reason - PERIODICAL keeps the server-wide totals reasonably live
     * between restarts of Plan's own extension-registration cycle.
     *
     * The @TableProvider methods below DO perform blocking DB reads (via
     * PlanStatsRepository) - this is intentional and safe specifically
     * because Plan calls DataExtension methods from its own async/on-demand
     * infrastructure, never from the plugin's own Bukkit main thread or any
     * Folia region thread - see PlanStatsRepository's class javadoc.
     */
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

    // ---- Player-scoped stats (shown on each player's Plan page) ----

    @NumberProvider(
            text = "Phantoms Spawned Nearby",
            description = "Lifetime count of phantoms actively spawned near this player by AnarchyPhantoms' End-spawner",
            iconName = "cloud",
            iconColor = Color.LIGHT_BLUE,
            priority = 100,
            showInPlayerTable = true
    )
    public long phantomsSpawnedNearby(UUID playerUUID) {
        return stats.getPhantomsSpawnedNear(playerUUID);
    }

    @NumberProvider(
            text = "Phantoms Provoked",
            description = "How many phantoms this player has provoked (first hit only; repeat attacks on an already-hostile phantom don't count again)",
            iconName = "bolt",
            iconColor = Color.RED,
            priority = 90,
            showInPlayerTable = true
    )
    public long phantomsProvoked(UUID playerUUID) {
        return stats.getProvocationsBy(playerUUID);
    }

    @NumberProvider(
            text = "Phantoms Active Nearby",
            description = "Phantoms currently within AnarchyPhantoms' spawn-check radius of this player, as of the last check cycle",
            iconName = "circle-nodes",
            iconColor = Color.LIGHT_BLUE,
            priority = 80
    )
    public long phantomsActiveNearby(UUID playerUUID) {
        return stats.getActivePhantomsNear(playerUUID);
    }

    @BooleanProvider(
            text = "Has Provoked a Phantom",
            description = "Whether this player has ever provoked a phantom",
            iconName = "skull",
            iconColor = Color.RED,
            priority = 70
    )
    public boolean hasProvokedAPhantom(UUID playerUUID) {
        return stats.getProvocationsBy(playerUUID) > 0;
    }

    @NumberProvider(
            text = "End-Spawn Location Misses",
            description = "Times AnarchyPhantoms rolled to spawn a phantom near this player but found no allowed surface block (e.g. end stone/chorus) in any sampled column nearby - common on thin bridges or void-heavy outer End islands",
            iconName = "triangle-exclamation",
            iconColor = Color.YELLOW,
            priority = 65,
            showInPlayerTable = true
    )
    public long endSpawnLocationMisses(UUID playerUUID) {
        return stats.getLocationPickMissesFor(playerUUID);
    }

    @StringProvider(
            text = "First Phantom Nearby",
            description = "When AnarchyPhantoms first actively spawned a phantom near this player",
            iconName = "hourglass-start",
            iconColor = Color.LIGHT_BLUE,
            priority = 60
    )
    public String firstPhantomNearby(UUID playerUUID) {
        return formatTimestamp(stats.getFirstSpawnedNearbyMillis(playerUUID));
    }

    @StringProvider(
            text = "Last Phantom Nearby",
            description = "When AnarchyPhantoms most recently actively spawned a phantom near this player",
            iconName = "hourglass-end",
            iconColor = Color.LIGHT_BLUE,
            priority = 50
    )
    public String lastPhantomNearby(UUID playerUUID) {
        return formatTimestamp(stats.getLastSpawnedNearbyMillis(playerUUID));
    }

    @StringProvider(
            text = "First Provocation",
            description = "When this player first provoked a phantom",
            iconName = "hourglass-start",
            iconColor = Color.RED,
            priority = 40
    )
    public String firstProvocation(UUID playerUUID) {
        return formatTimestamp(stats.getFirstProvocationMillis(playerUUID));
    }

    @StringProvider(
            text = "Last Provocation",
            description = "When this player most recently provoked a phantom",
            iconName = "hourglass-end",
            iconColor = Color.RED,
            priority = 30
    )
    public String lastProvocation(UUID playerUUID) {
        return formatTimestamp(stats.getLastProvocationMillis(playerUUID));
    }

    /**
     * Per-player recent-activity timeline - the headline addition of the
     * event-log rewrite. Every row is one real event this player was
     * involved in (spawn, provocation, location-pick miss), newest first,
     * with the git commit that produced it folded into the Detail column so
     * an admin can immediately tell which build of the plugin logged a
     * given row without leaving this table.
     *
     * Player tables are capped at 4 columns by Plan (see @TableProvider's
     * own documentation) - Time / Event / Location / Detail is the
     * information-density-maximizing split within that cap: Detail packs
     * cause label + roll value + git commit into one cell (see
     * {@link #buildDetailCell}) rather than needing a 5th/6th column Plan
     * won't render.
     *
     * Returns an empty table (rather than throwing or omitting the
     * provider) when {@link #repository} is null - i.e. Plan's Query API
     * wasn't available at registration time - so the rest of this
     * extension's stats still render normally on a Plan build old enough to
     * lack persistence.
     */
    @TableProvider(tableColor = Color.LIGHT_BLUE)
    public Table recentActivity(UUID playerUUID) {
        Table.Factory table = Table.builder()
                .columnOne("Time", Icon.called("clock").of(Family.SOLID).build())
                .columnTwo("Event", Icon.called("wind").of(Family.SOLID).build())
                .columnThree("Location", Icon.called("location-dot").of(Family.SOLID).build())
                .columnFour("Detail", Icon.called("circle-info").of(Family.SOLID).build());

        if (repository == null) {
            return table.build();
        }

        List<PhantomEvent> events = repository.loadRecentEventsForPlayer(playerUUID);
        for (PhantomEvent event : events) {
            table.addRow(
                    TABLE_TIMESTAMP_FORMAT.format(Instant.ofEpochMilli(event.atMillis())),
                    eventLabel(event.type()),
                    formatLocation(event),
                    buildDetailCell(event)
            );
        }
        return table.build();
    }

    // ---- Server-scoped stats (shown on Plan's server overview page) ----

    @NumberProvider(
            text = "Total Phantoms Spawned",
            description = "Lifetime count of phantoms actively spawned in The End by AnarchyPhantoms, across all players",
            iconName = "cloud",
            iconColor = Color.LIGHT_BLUE,
            priority = 100
    )
    public long totalPhantomsSpawned() {
        return stats.getTotalEndSpawnerSpawns();
    }

    @NumberProvider(
            text = "Total Provocations",
            description = "Lifetime count of phantoms provoked (turned hostile) across the whole server",
            iconName = "bolt",
            iconColor = Color.RED,
            priority = 90
    )
    public long totalProvocations() {
        return stats.getTotalProvocations();
    }

    @PercentageProvider(
            text = "End-Spawner Success Rate",
            description = "Share of AnarchyPhantoms' active spawn attempts that resulted in a live phantom, rather than being vetoed after world.spawn() (e.g. by the surface/dimension checks)",
            iconName = "chart-line",
            iconColor = Color.LIGHT_BLUE,
            priority = 80
    )
    public double endSpawnerSuccessRate() {
        return stats.getEndSpawnerSuccessRate();
    }

    @NumberProvider(
            text = "Total Location Pick Misses",
            description = "Server-wide count of pickSpawnLocation exhausting every sampled column with no allowed surface block found - i.e. attempts where the End-spawner never even reached world.spawn(), distinct from vetoed spawns above",
            iconName = "triangle-exclamation",
            iconColor = Color.YELLOW,
            priority = 75
    )
    public long totalLocationPickMisses() {
        return stats.getTotalLocationPickMisses();
    }

    @PercentageProvider(
            text = "Location Pick Miss Rate",
            description = "Share of all End-spawner attempts (successful spawns + vetoed spawns + location-pick misses) that missed before ever reaching world.spawn(). A high/rising rate usually indicates allowed-surface-blocks or the spawn columns' horizontal spread need tuning for this map's terrain (thin bridges, void-heavy outer islands), rather than an issue with the surface/dimension veto checks themselves",
            iconName = "chart-line",
            iconColor = Color.YELLOW,
            priority = 70
    )
    public double locationPickMissRate() {
        return stats.getLocationPickMissRate();
    }

    @NumberProvider(
            text = "Total Vetoed Spawns",
            description = "Server-wide count of End-spawner attempts that reached world.spawn() but were rejected afterward (e.g. by PhantomSpawnListener's surface/dimension checks, or another plugin)",
            iconName = "ban",
            iconColor = Color.RED,
            priority = 65
    )
    public long totalVetoedSpawns() {
        return stats.getTotalEndSpawnerVetoedSpawns();
    }

    /**
     * Server-wide recent-activity timeline - every player's events
     * interleaved, newest first, plus unattributed events (SPAWN_VETOED has
     * no single attributable player - see PhantomEvent's javadoc) that
     * would otherwise never show up on any player's own table above.
     *
     * Server tables get one more column than player tables (5 vs 4 - see
     * @TableProvider's documentation), spent here on a dedicated Player
     * column, since a server-wide view is far less useful without knowing
     * whose activity each row represents.
     *
     * Same null-repository fallback as {@link #recentActivity(UUID)}.
     */
    @TableProvider(tableColor = Color.LIGHT_BLUE)
    public Table serverRecentActivity() {
        Table.Factory table = Table.builder()
                .columnOne("Time", Icon.called("clock").of(Family.SOLID).build())
                .columnTwo("Player", Icon.called("user").of(Family.SOLID).build())
                .columnThree("Event", Icon.called("wind").of(Family.SOLID).build())
                .columnFour("Location", Icon.called("location-dot").of(Family.SOLID).build());
        // Git commit is reported via the separate serverRecentActivityBuild()
        // table below rather than a 5th column here - see that method's
        // javadoc for why.

        if (repository == null) {
            return table.build();
        }

        List<PhantomEvent> events = repository.loadRecentServerEvents();
        for (PhantomEvent event : events) {
            table.addRow(
                    TABLE_TIMESTAMP_FORMAT.format(Instant.ofEpochMilli(event.atMillis())),
                    playerLabel(event.playerId()),
                    eventLabel(event.type()),
                    formatLocation(event)
            );
        }
        return table.build();
    }

    /**
     * The git commit hash behind each of the same rows shown in
     * {@link #serverRecentActivity()}, as its own single-column table.
     *
     * Plan's officially documented @TableProvider usage (see
     * https://github.com/plan-player-analytics/Plan/wiki/APIv5---DataExtension-API#tableprovider)
     * only shows {@code columnOne}..{@code columnFour} on {@code Table.builder()},
     * even though server tables are permitted to display up to 5 columns -
     * the extra server column doesn't have a documented builder method to
     * set. Rather than guess at an undocumented method name that may not
     * exist in the Plan version this plugin compiles against (see pom.xml),
     * the git commit is split out into this second, adjacent table -
     * one row per event, in the same order as serverRecentActivity()'s
     * rows - so it renders reliably using only the documented API. This is
     * the server-wide answer to "log the git hash so I can look back and
     * refer to the version the plugin was on when shit was logged"; the
     * per-player table above fits the commit into its Detail column
     * instead (see buildDetailCell), since a 4-column table has no room to
     * spare for a dedicated column.
     */
    @TableProvider(tableColor = Color.LIGHT_BLUE)
    public Table serverRecentActivityBuild() {
        Table.Factory table = Table.builder()
                .columnOne("Git Commit", Icon.called("code-commit").of(Family.SOLID).build());

        if (repository == null) {
            return table.build();
        }

        for (PhantomEvent event : repository.loadRecentServerEvents()) {
            table.addRow(event.gitCommitAbbrev() + (event.gitDirty() ? " (dirty)" : ""));
        }
        return table.build();
    }

    private static String eventLabel(PhantomEvent.Type type) {
        return switch (type) {
            case SPAWN_SUCCESS -> "Spawned";
            case SPAWN_VETOED -> "Vetoed";
            case LOCATION_PICK_MISS -> "Loc. Miss";
            case PROVOCATION -> "Provoked";
            case PROVOCATION_EXPIRED -> "Calmed Down";
        };
    }

    /** "world @ x,y,z", or "-" if location context isn't available for this event type. */
    private static String formatLocation(PhantomEvent event) {
        if (event.worldName() == null || event.x() == null || event.y() == null || event.z() == null) {
            return "-";
        }
        return event.worldName() + " @ " + event.x() + "," + event.y() + "," + event.z();
    }

    /**
     * Packs cause label, roll value, and git commit into one Detail cell for
     * the per-player table (which has no room for separate columns for
     * each - see {@link #recentActivity(UUID)}'s javadoc). Truncated
     * defensively to stay under Plan's 50-character-per-cell limit even if
     * a future cause label runs long; roll value is formatted to 3 decimal
     * places since more precision than that adds length without adding
     * anything readable at a glance.
     */
    private static String buildDetailCell(PhantomEvent event) {
        StringBuilder detail = new StringBuilder();
        if (event.rollValue() != null) {
            detail.append("roll=").append(String.format("%.3f", event.rollValue())).append(' ');
        }
        detail.append(event.gitCommitAbbrev());
        if (event.gitDirty()) {
            detail.append("*");
        }
        String result = detail.toString();
        return result.length() <= 50 ? result : result.substring(0, 50);
    }

    private static String playerLabel(UUID playerId) {
        return playerId != null ? playerId.toString().substring(0, 8) : "(none)";
    }

    // Group-scoped provider (@GroupProvider, Group parameter) intentionally
    // omitted: AnarchyPhantoms has no concept of player groupings (jobs,
    // towns, permission tiers, etc.) to report against - a @GroupProvider
    // only makes sense once such a grouping exists to hang it off. If the
    // plugin ever gains one (e.g. per-region "zones"), add a method here
    // taking a com.djrapitops.plan.extension.Group parameter rather than
    // introducing a new provider type.
}
