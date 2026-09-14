package com.anarchyphantoms.phantomcontrol;

import com.djrapitops.plan.query.QueryService;

import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Types;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

/**
 * Persists every {@link PhantomEvent} into a single event-log table inside
 * Plan Player Analytics' own database, rather than a separate SQLite file
 * (or any other storage) of this plugin's own. This is deliberate:
 *  - AnarchyPhantoms otherwise has zero database footprint, and Plan (when
 *    installed) is already configured with a working, admin-chosen database
 *    connection (SQLite or MySQL) - reusing it via Plan's Query API means
 *    server owners never type a second set of DB credentials anywhere for
 *    this plugin, and there's no second connection pool/file to manage,
 *    back up, or go stale.
 *  - This exact pattern - a plugin creating its own table inside Plan's
 *    database via QueryService - is Plan's own documented approach for
 *    plugins that don't already have their own storage; see
 *    https://github.com/plan-player-analytics/Plan/wiki/Query-API-Getting-started
 *
 * SCHEMA: one append-only event-log table ({@link #EVENTS_TABLE}), one row
 * per {@link PhantomEvent} - a genuine replacement for the old design (a
 * single upserted counters row per player), which threw away everything a
 * debug-log line actually shows: exact coordinates, surface material, cause
 * attribution, and the chance-roll value that gated the event. Every number
 * this class reports to {@link PhantomStatsTracker} (and, transitively, to
 * Plan's UI - see AnarchyPhantomsDataExtension) is now computed BY QUERYING
 * this table, not maintained as a separately-updated running total - so the
 * event log is the single source of truth and aggregates can never drift
 * from what actually happened. Every row also carries the git commit hash
 * (and dirty-tree flag) of the plugin build that produced it, so any logged
 * event can be traced back to exactly which version of the plugin logged it
 * - see PhantomEvent's javadoc.
 *
 * Isolated in its own class for the same reason as PlanHook and
 * AnarchyPhantomsDataExtension (see PlanHook's class javadoc): every
 * com.djrapitops.plan.* import must live only in classes that are never
 * loaded/verified unless Plan is actually present, or a server without
 * Plan installed would hit NoClassDefFoundError just from this plugin
 * loading normally.
 *
 * Every write goes through {@link QueryService#execute}, which Plan runs
 * asynchronously on its own DB thread(s) - exactly per Plan's own Query API
 * tutorial examples, which pass a plain lambda directly with no wrapping
 * try/catch of their own. Nothing here ever calls Future#get() to wait on
 * that - PhantomStatsTracker's record* methods run on hot call sites
 * (including Folia per-entity/per-region scheduler threads), so this class
 * fires each write and returns immediately; a write failure is handled
 * however Plan's own async executor handles it, the same as any other
 * plugin using this documented pattern - a missed log write is never worth
 * risking a stall in actual phantom spawn/behavior logic. The one exception
 * is the load*() methods used for startup hydration and Plan's table/number
 * providers, which intentionally block via {@link QueryService#query} - see
 * their javadoc for why that's safe.
 */
final class PlanStatsRepository implements PhantomStatsTracker.StatsPersistenceSink {

    private static final String EVENTS_TABLE = "ap_phantom_events";

    /**
     * How many of the most recent events {@link #loadRecentEventsForPlayer}/
     * {@link #loadRecentServerEvents} pull back, for Plan's @TableProvider
     * timelines (see AnarchyPhantomsDataExtension). Capped, not unbounded:
     * these tables render directly on Plan's web page, and a very active
     * player's lifetime event count could otherwise mean a multi-thousand-
     * row result set fetched on every page load for no display benefit
     * (Plan itself only ever shows a handful of rows at a time).
     */
    private static final int RECENT_EVENTS_LIMIT = 25;

    private final QueryService queryService;

    PlanStatsRepository(QueryService queryService) {
        this.queryService = queryService;
        createTableIfMissing();
    }

    /**
     * CREATE TABLE syntax differs between SQLite and MySQL (Plan's two
     * supported backends) for auto-increment primary-key declarations -
     * QueryService#getDBType() is Plan's documented way to branch on this,
     * matching the pattern used in Plan's own Query API tutorial.
     *
     * uuid is nullable: SPAWN_VETOED events (see PhantomEvent's javadoc)
     * have no single attributable player. Every other nullable column
     * mirrors a nullable field on PhantomEvent itself for the same reason -
     * not every event type carries every kind of context.
     */
    private void createTableIfMissing() {
        boolean sqlite = "SQLITE".equalsIgnoreCase(queryService.getDBType());

        String idColumn = sqlite
                ? "id INTEGER PRIMARY KEY AUTOINCREMENT,"
                : "id BIGINT NOT NULL AUTO_INCREMENT PRIMARY KEY,";

        String sql = "CREATE TABLE IF NOT EXISTS " + EVENTS_TABLE + " (" +
                idColumn +
                "event_type varchar(32) NOT NULL," +
                "uuid varchar(36)," +
                "at_millis bigint NOT NULL," +
                "world_name varchar(64)," +
                "x int," +
                "y int," +
                "z int," +
                "surface_material varchar(64)," +
                "cause_label varchar(255)," +
                "roll_value double," +
                "git_commit varchar(40) NOT NULL DEFAULT 'unknown'," +
                "git_dirty boolean NOT NULL DEFAULT false" +
                ')';
        queryService.execute(sql, PreparedStatement::execute);

        // Indexes matching this class's own query shapes below: per-player
        // timelines/counts filter on (uuid, at_millis), server-wide
        // timelines/counts filter on (event_type, at_millis). Neither
        // SQLite nor MySQL support "CREATE INDEX IF NOT EXISTS" identically
        // across every version this plugin might run against, so failures
        // here (index already exists) are expected on every enable after
        // the first and simply swallowed by tryCreateIndex.
        tryCreateIndex("idx_ap_events_uuid_time", "uuid, at_millis");
        tryCreateIndex("idx_ap_events_type_time", "event_type, at_millis");
    }

    private void tryCreateIndex(String indexName, String columns) {
        try {
            queryService.execute("CREATE INDEX " + indexName + " ON " + EVENTS_TABLE + " (" + columns + ")",
                    PreparedStatement::execute);
        } catch (RuntimeException alreadyExistsOrUnsupported) {
            // Expected on every enable after the first (index already
            // exists) - not worth a WARNING since it's the normal steady
            // state, not a failure.
        }
    }

    // ---- Writes (StatsPersistenceSink) ----
    //
    // Every write is a plain INSERT - this table is append-only, unlike the
    // old design's per-player upserts. There is no update-in-place and
    // therefore no upsert-syntax divergence between SQLite/MySQL to branch
    // on here (contrast the old PlanStatsRepository, which needed
    // ON CONFLICT/ON DUPLICATE KEY branches for every write).

    @Override
    public void onEvent(PhantomEvent event) {
        String sql = "INSERT INTO " + EVENTS_TABLE +
                " (event_type, uuid, at_millis, world_name, x, y, z, surface_material, cause_label, roll_value, git_commit, git_dirty)" +
                " VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)";
        // Passed directly to QueryService#execute exactly like Plan's own
        // Query API tutorial examples (a plain lambda that sets parameters
        // and calls statement.execute()) - see
        // https://github.com/plan-player-analytics/Plan/wiki/Query-API-Getting-started.
        // No try/catch for SQLException here: Plan's own tutorial examples
        // call statement.execute()/executeUpdate() inside this same lambda
        // shape with no such wrapping, so QueryService's functional
        // parameter type already accommodates the checked exception: it is
        // never named directly in this codebase (its exact type isn't
        // documented anywhere reachable), only ever used as an inferred
        // lambda target, matching how Plan's own examples use it.
        queryService.execute(sql, statement -> {
            statement.setString(1, event.type().name());
            if (event.playerId() != null) {
                statement.setString(2, event.playerId().toString());
            } else {
                statement.setNull(2, Types.VARCHAR);
            }
            statement.setLong(3, event.atMillis());
            setNullableString(statement, 4, event.worldName());
            setNullableInt(statement, 5, event.x());
            setNullableInt(statement, 6, event.y());
            setNullableInt(statement, 7, event.z());
            setNullableString(statement, 8, event.surfaceMaterial());
            setNullableString(statement, 9, event.causeLabel());
            if (event.rollValue() != null) {
                statement.setDouble(10, event.rollValue());
            } else {
                statement.setNull(10, Types.DOUBLE);
            }
            statement.setString(11, event.gitCommitAbbrev());
            statement.setBoolean(12, event.gitDirty());
            statement.execute();
        });
    }

    private static void setNullableString(PreparedStatement statement, int index, String value) throws SQLException {
        if (value != null) {
            statement.setString(index, value);
        } else {
            statement.setNull(index, Types.VARCHAR);
        }
    }

    private static void setNullableInt(PreparedStatement statement, int index, Integer value) throws SQLException {
        if (value != null) {
            statement.setInt(index, value);
        } else {
            statement.setNull(index, Types.INTEGER);
        }
    }

    // ---- Reads ----

    /**
     * Loads every persisted player's aggregate counters/timestamps, derived
     * by querying the event log (GROUP BY uuid), keyed by UUID. Called once
     * by PlanHook during startup hydration. Blocking (via
     * {@link QueryService#query}) is acceptable here specifically because
     * this runs exactly once, synchronously, during plugin enable - before
     * any player has joined and before any Folia region task that depends
     * on this tracker has started - never from a later hot path.
     */
    Map<UUID, PhantomStatsTracker.PersistedPlayerCounters> loadAllPlayerCounters() {
        String sql = "SELECT" +
                " uuid," +
                " SUM(CASE WHEN event_type = 'SPAWN_SUCCESS' THEN 1 ELSE 0 END) AS phantoms_spawned_nearby," +
                " SUM(CASE WHEN event_type = 'PROVOCATION' THEN 1 ELSE 0 END) AS provocations," +
                " SUM(CASE WHEN event_type = 'LOCATION_PICK_MISS' THEN 1 ELSE 0 END) AS location_pick_misses," +
                " MIN(CASE WHEN event_type = 'SPAWN_SUCCESS' THEN at_millis END) AS first_spawned_nearby_millis," +
                " MAX(CASE WHEN event_type = 'SPAWN_SUCCESS' THEN at_millis END) AS last_spawned_nearby_millis," +
                " MIN(CASE WHEN event_type = 'PROVOCATION' THEN at_millis END) AS first_provocation_millis," +
                " MAX(CASE WHEN event_type = 'PROVOCATION' THEN at_millis END) AS last_provocation_millis," +
                " MAX(CASE WHEN event_type = 'LOCATION_PICK_MISS' THEN at_millis END) AS last_location_pick_miss_millis" +
                " FROM " + EVENTS_TABLE +
                " WHERE uuid IS NOT NULL" +
                " GROUP BY uuid";

        return queryService.query(sql, statement -> {
            Map<UUID, PhantomStatsTracker.PersistedPlayerCounters> result = new HashMap<>();
            try (ResultSet set = statement.executeQuery()) {
                while (set.next()) {
                    UUID uuid = UUID.fromString(set.getString("uuid"));
                    result.put(uuid, new PhantomStatsTracker.PersistedPlayerCounters(
                            set.getLong("phantoms_spawned_nearby"),
                            set.getLong("provocations"),
                            set.getLong("location_pick_misses"),
                            0L, // activeNearby is intentionally never persisted - see PhantomStatsTracker#reportActiveNearby
                            set.getLong("first_spawned_nearby_millis"),
                            set.getLong("last_spawned_nearby_millis"),
                            set.getLong("first_provocation_millis"),
                            set.getLong("last_provocation_millis"),
                            set.getLong("last_location_pick_miss_millis")
                    ));
                }
            }
            return result;
        });
    }

    /**
     * Loads the server-wide totals, derived from the event log the same way
     * as {@link #loadAllPlayerCounters()} but without a GROUP BY uuid - one
     * row, covering every player combined. total_end_spawner_vetoed_spawns
     * is computed here too now (unlike the old schema's dedicated totals
     * row) since it's just as reproducible from the event log as everything
     * else - SPAWN_VETOED events simply have uuid = NULL.
     */
    PhantomStatsTracker.PersistedServerTotals loadServerTotals() {
        String sql = "SELECT" +
                " SUM(CASE WHEN event_type = 'SPAWN_SUCCESS' THEN 1 ELSE 0 END) AS total_spawns," +
                " SUM(CASE WHEN event_type = 'SPAWN_VETOED' THEN 1 ELSE 0 END) AS total_vetoed," +
                " SUM(CASE WHEN event_type = 'PROVOCATION' THEN 1 ELSE 0 END) AS total_provocations," +
                " SUM(CASE WHEN event_type = 'LOCATION_PICK_MISS' THEN 1 ELSE 0 END) AS total_misses," +
                " SUM(CASE WHEN event_type IN ('SPAWN_SUCCESS', 'LOCATION_PICK_MISS') THEN 1 ELSE 0 END) AS total_pick_attempts" +
                " FROM " + EVENTS_TABLE;

        return queryService.query(sql, statement -> {
            try (ResultSet set = statement.executeQuery()) {
                if (!set.next()) {
                    return new PhantomStatsTracker.PersistedServerTotals(0L, 0L, 0L, 0L, 0L);
                }
                // SUM() over zero rows returns SQL NULL, not 0, on both
                // SQLite and MySQL - getLong() already maps SQL NULL to
                // Java 0L, so no explicit wasNull() check is needed here.
                return new PhantomStatsTracker.PersistedServerTotals(
                        set.getLong("total_spawns"),
                        set.getLong("total_vetoed"),
                        set.getLong("total_provocations"),
                        set.getLong("total_misses"),
                        set.getLong("total_pick_attempts")
                );
            }
        });
    }

    /**
     * Loads this player's most recent events (newest first, capped at
     * {@link #RECENT_EVENTS_LIMIT}), for AnarchyPhantomsDataExtension's
     * per-player @TableProvider timeline. Unlike the startup-hydration
     * reads above, this is called from Plan's own periodic/on-demand
     * extension-method calls (see AnarchyPhantomsDataExtension), which
     * already run off Plan's own thread(s), not the plugin's hot call
     * sites - so a blocking query here doesn't risk stalling phantom
     * spawn/behavior logic.
     */
    List<PhantomEvent> loadRecentEventsForPlayer(UUID playerId) {
        String sql = "SELECT * FROM " + EVENTS_TABLE +
                " WHERE uuid = ? ORDER BY at_millis DESC LIMIT " + RECENT_EVENTS_LIMIT;
        return queryService.query(sql, statement -> {
            statement.setString(1, playerId.toString());
            return readEvents(statement);
        });
    }

    /** Same as {@link #loadRecentEventsForPlayer}, but server-wide (every player, plus unattributed events like SPAWN_VETOED). */
    List<PhantomEvent> loadRecentServerEvents() {
        String sql = "SELECT * FROM " + EVENTS_TABLE +
                " ORDER BY at_millis DESC LIMIT " + RECENT_EVENTS_LIMIT;
        return queryService.query(sql, PlanStatsRepository::readEvents);
    }

    private static List<PhantomEvent> readEvents(PreparedStatement statement) throws SQLException {
        List<PhantomEvent> events = new ArrayList<>();
        try (ResultSet set = statement.executeQuery()) {
            while (set.next()) {
                String uuidString = set.getString("uuid");
                UUID uuid = uuidString != null ? UUID.fromString(uuidString) : null;

                events.add(new PhantomEvent(
                        PhantomEvent.Type.valueOf(set.getString("event_type")),
                        uuid,
                        set.getLong("at_millis"),
                        set.getString("world_name"),
                        getNullableInt(set, "x"),
                        getNullableInt(set, "y"),
                        getNullableInt(set, "z"),
                        set.getString("surface_material"),
                        set.getString("cause_label"),
                        getNullableDouble(set, "roll_value"),
                        set.getString("git_commit"),
                        set.getBoolean("git_dirty")
                ));
            }
        }
        return events;
    }

    private static Integer getNullableInt(ResultSet set, String column) throws SQLException {
        int value = set.getInt(column);
        return set.wasNull() ? null : value;
    }

    private static Double getNullableDouble(ResultSet set, String column) throws SQLException {
        double value = set.getDouble(column);
        return set.wasNull() ? null : value;
    }

}
