package com.anarchyphantoms.phantomcontrol;

import com.djrapitops.plan.query.QueryService;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Types;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * AnarchyPhantoms' storage inside Plan Player Analytics' own database
 * (SQLite or MySQL/MariaDB, whichever Plan uses), through Plan's Query API.
 * Server owners never configure a second database.
 *
 * <h2>Schema (version 2)</h2>
 * <ul>
 *   <li>{@value #EVENTS}: one row per {@link PhantomEvent}, the detailed log
 *       behind the "recent activity" tables. Pruned after the configured
 *       retention period.</li>
 *   <li>{@value #PLAYER_TOTALS}: one row per (server, player) with lifetime
 *       counts and first/last timestamps.</li>
 *   <li>{@value #SERVER_TOTALS}: one row per server with lifetime totals,
 *       including how many warnings/errors the plugin itself logged (see
 *       {@link PluginErrorLogHandler}).</li>
 * </ul>
 * The plugin's own warnings and errors are rows in the same event log
 * ({@code PLUGIN_WARNING} / {@code PLUGIN_ERROR}, message in
 * {@code cause_label}), read separately from phantom activity so they never
 * crowd it out of the recent-activity tables.
 * <b>Every row in all three tables carries the 7-character git commit of
 * the plugin build that wrote it</b> ({@code git_commit}, plus
 * {@code git_dirty} for builds with uncommitted changes). On an event that's
 * the build that logged it; on a totals row, the build that last updated it.
 * So if a particular version misbehaves, its rows can be found with e.g.
 * {@code SELECT * FROM ap_phantom_events WHERE git_commit = 'a1b2c3d'}
 * (indexed).
 *
 * <p>Totals are updated in the <i>same transaction</i> as the events they
 * count, so they can't drift from the log, and they survive the log being
 * pruned. Reading a player's stats is a single primary-key lookup instead of
 * aggregating their whole history. Every row carries Plan's server UUID, so
 * servers on a network sharing one MySQL database keep separate stats, the
 * same way Plan's own per-server data works.
 *
 * <h2>Plan behaviors this class works around (verified in Plan's source)</h2>
 * <ul>
 *   <li>{@link QueryService#execute} is asynchronous, and its future
 *       completes <i>normally even when the transaction failed</i>: Plan logs
 *       the error and swallows it. So every write here records whether our
 *       own code ran to the end and checks that afterwards
 *       ({@link #executeAndAwait}), instead of trusting the future.</li>
 *   <li>Plan wraps SQL errors from Query API callbacks in a runtime exception
 *       that skips its own rollback. On SQLite (one shared connection) a
 *       half-applied batch would then be committed by Plan's next
 *       transaction. Every multi-statement write here rolls back itself on
 *       failure.</li>
 *   <li>Failed DDL is logged by Plan as an ERROR. So schema setup checks what
 *       already exists first and never runs a statement it expects to fail
 *       (the old "CREATE INDEX and ignore the error" approach produced an
 *       ERROR in Plan's log on every restart).</li>
 * </ul>
 *
 * <p>Blocking methods ({@link #initializeSchema}, reads, {@link #writeBatch})
 * must only be called off the main thread: from PlanHook's async tasks or
 * from Plan's own extension threads.
 *
 * <p>Bound to one {@link QueryService} instance. After a Plan reload,
 * PlanHook creates a new repository for Plan's new instance.
 */
final class PlanStatsRepository implements PhantomEventWriter.EventStore {

    static final String EVENTS = "ap_phantom_events";
    static final String PLAYER_TOTALS = "ap_phantom_player_totals";
    static final String SERVER_TOTALS = "ap_phantom_totals";

    static final int PLAYER_TIMELINE_LIMIT = 25;
    static final int SERVER_TIMELINE_LIMIT = 50;
    static final int PLUGIN_PROBLEM_TIMELINE_LIMIT = 25;

    /** SQL list of the event types that are plugin problems rather than phantom activity. */
    private static final String PLUGIN_PROBLEM_TYPES =
            "('" + PhantomEvent.Type.PLUGIN_WARNING.name() + "', '" + PhantomEvent.Type.PLUGIN_ERROR.name() + "')";

    /** How long a write waits for Plan's transaction queue before checking whether it can safely give up. */
    private static final long WRITE_WAIT_SECONDS = 60L;

    private static final String EVENT_COLUMNS = "event_type, uuid, player_name, at_millis, world_name, x, y, z, "
            + "surface_material, cause_label, roll_value, git_commit, git_dirty";

    private final QueryService db;
    private final String serverUuid;
    private final boolean sqlite;
    /** The running build, stamped on rows this class writes itself (rebuilt totals). */
    private final String buildCommit;
    private final boolean buildDirty;

    PlanStatsRepository(QueryService db, UUID serverUuid, String buildCommit, boolean buildDirty) {
        this.db = db;
        this.serverUuid = serverUuid.toString();
        this.sqlite = "SQLITE".equalsIgnoreCase(db.getDBType());
        this.buildCommit = BuildInfo.toShortHash(buildCommit);
        this.buildDirty = buildDirty;
    }

    QueryService queryService() {
        return db;
    }

    String databaseType() {
        return sqlite ? "SQLite" : "MySQL";
    }

    // =====================================================================
    // Schema
    // =====================================================================

    /** What {@link #initializeSchema()} had to do, for the startup log line. */
    record SchemaReport(boolean createdEventLog, boolean migratedLegacyLog, int legacyRowsClaimed,
                        boolean rebuiltTotals, int playersWithTotals) {
    }

    /**
     * Brings the schema up to date. Idempotent and safe to re-run: every step
     * checks the current state first, so a crash part-way through is simply
     * finished on the next start, and a normal restart runs no DDL at all.
     */
    SchemaReport initializeSchema() {
        boolean createdEventLog = false;
        boolean migratedLegacyLog = false;

        if (!tableExists(EVENTS)) {
            executeAndAwait(createEventsTableSql(), PreparedStatement::execute);
            createdEventLog = true;
        } else {
            // A version-1 table (before server UUIDs and player names were stored).
            if (!columnExists(EVENTS, "server_uuid")) {
                executeAndAwait("ALTER TABLE " + EVENTS + " ADD COLUMN server_uuid varchar(36)", PreparedStatement::execute);
                migratedLegacyLog = true;
            }
            if (!columnExists(EVENTS, "player_name")) {
                executeAndAwait("ALTER TABLE " + EVENTS + " ADD COLUMN player_name varchar(36)", PreparedStatement::execute);
                migratedLegacyLog = true;
            }
        }

        // Version-1 rows have no server UUID: give them to this server. Runs
        // every start (cheap, indexed, usually updates nothing) so it also
        // finishes an interrupted migration.
        AtomicInteger claimed = new AtomicInteger();
        executeAndAwait("UPDATE " + EVENTS + " SET server_uuid = ? WHERE server_uuid IS NULL", statement -> {
            statement.setString(1, serverUuid);
            claimed.set(statement.executeUpdate());
        });

        if (migratedLegacyLog) {
            // Older builds could stamp longer abbreviations; every row's hash is 7 characters.
            executeAndAwait("UPDATE " + EVENTS + " SET git_commit = SUBSTR(git_commit, 1, " + BuildInfo.SHORT_HASH_LENGTH
                    + ") WHERE LENGTH(git_commit) > " + BuildInfo.SHORT_HASH_LENGTH, PreparedStatement::execute);
        }

        ensureIndex("idx_ap_events_server_time", EVENTS, "server_uuid, at_millis");
        ensureIndex("idx_ap_events_server_player", EVENTS, "server_uuid, uuid, at_millis");
        ensureIndex("idx_ap_events_uuid_time", EVENTS, "uuid, at_millis");
        ensureIndex("idx_ap_events_build", EVENTS, "git_commit, at_millis");
        // The Plugin Errors table looks up a handful of rare rows among
        // every phantom event; without this it would scan the whole log.
        ensureIndex("idx_ap_events_server_type", EVENTS, "server_uuid, event_type, at_millis");

        if (!tableExists(PLAYER_TOTALS)) {
            executeAndAwait(createPlayerTotalsTableSql(), PreparedStatement::execute);
        }
        ensureIndex("idx_ap_player_totals_uuid", PLAYER_TOTALS, "uuid");
        if (!tableExists(SERVER_TOTALS)) {
            executeAndAwait(createServerTotalsTableSql(), PreparedStatement::execute);
        }
        for (String table : List.of(PLAYER_TOTALS, SERVER_TOTALS)) {
            ensureColumn(table, "git_commit", BUILD_COMMIT_COLUMN);
            ensureColumn(table, "git_dirty", BUILD_DIRTY_COLUMN);
        }
        // Added after schema version 2 shipped. Starting at 0 is right: no
        // build before these columns logged plugin problems.
        ensureColumn(SERVER_TOTALS, "plugin_warnings", COUNTER_COLUMN);
        ensureColumn(SERVER_TOTALS, "plugin_errors", COUNTER_COLUMN);

        // This server's totals row is written in the same transaction as
        // every batch of events, so if it's missing, the totals have never
        // been built here (fresh install, upgrade from version 1, or after
        // /plan db clear): rebuild them from the event log.
        boolean rebuiltTotals = false;
        if (!serverTotalsRowExists()) {
            rebuildTotalsFromEventLog();
            rebuiltTotals = true;
        }

        return new SchemaReport(createdEventLog, migratedLegacyLog, claimed.get(), rebuiltTotals, countPlayersWithTotals());
    }

    private String createEventsTableSql() {
        return "CREATE TABLE IF NOT EXISTS " + EVENTS + " ("
                + (sqlite ? "id INTEGER PRIMARY KEY AUTOINCREMENT," : "id BIGINT NOT NULL AUTO_INCREMENT PRIMARY KEY,")
                + "server_uuid varchar(36),"
                + "event_type varchar(32) NOT NULL,"
                + "uuid varchar(36),"
                + "player_name varchar(36),"
                + "at_millis bigint NOT NULL,"
                + "world_name varchar(64),"
                + "x int,"
                + "y int,"
                + "z int,"
                + "surface_material varchar(64),"
                + "cause_label varchar(255),"
                + "roll_value double,"
                + "git_commit " + BUILD_COMMIT_COLUMN + ","
                + "git_dirty " + BUILD_DIRTY_COLUMN
                + ")";
    }

    /** Kept at varchar(40) to match the version-1 event log; values are always 7 characters. */
    private static final String BUILD_COMMIT_COLUMN = "varchar(40) NOT NULL DEFAULT 'unknown'";
    private static final String BUILD_DIRTY_COLUMN = "boolean NOT NULL DEFAULT false";
    private static final String COUNTER_COLUMN = "bigint NOT NULL DEFAULT 0";

    private static String createPlayerTotalsTableSql() {
        return "CREATE TABLE IF NOT EXISTS " + PLAYER_TOTALS + " ("
                + "server_uuid varchar(36) NOT NULL,"
                + "uuid varchar(36) NOT NULL,"
                + "spawned_nearby bigint NOT NULL DEFAULT 0,"
                + "provocations bigint NOT NULL DEFAULT 0,"
                + "location_misses bigint NOT NULL DEFAULT 0,"
                + "first_spawned_at bigint,"
                + "last_spawned_at bigint,"
                + "first_provoked_at bigint,"
                + "last_provoked_at bigint,"
                + "last_miss_at bigint,"
                + "git_commit " + BUILD_COMMIT_COLUMN + ","
                + "git_dirty " + BUILD_DIRTY_COLUMN + ","
                + "PRIMARY KEY (server_uuid, uuid)"
                + ")";
    }

    private static String createServerTotalsTableSql() {
        return "CREATE TABLE IF NOT EXISTS " + SERVER_TOTALS + " ("
                + "server_uuid varchar(36) NOT NULL PRIMARY KEY,"
                + "spawns bigint NOT NULL DEFAULT 0,"
                + "vetoed bigint NOT NULL DEFAULT 0,"
                + "provocations bigint NOT NULL DEFAULT 0,"
                + "location_misses bigint NOT NULL DEFAULT 0,"
                + "calmed_down bigint NOT NULL DEFAULT 0,"
                + "plugin_warnings " + COUNTER_COLUMN + ","
                + "plugin_errors " + COUNTER_COLUMN + ","
                + "git_commit " + BUILD_COMMIT_COLUMN + ","
                + "git_dirty " + BUILD_DIRTY_COLUMN
                + ")";
    }

    private boolean tableExists(String table) {
        String sql = sqlite
                ? "SELECT 1 FROM sqlite_master WHERE type = 'table' AND name = ?"
                : "SELECT 1 FROM information_schema.TABLES WHERE TABLE_SCHEMA = DATABASE() AND TABLE_NAME = ?";
        return exists(sql, table);
    }

    private boolean columnExists(String table, String column) {
        if (sqlite) {
            // PRAGMA can't take a bound table name; the name is one of this class's constants.
            return db.query("PRAGMA table_info(" + table + ")", statement -> {
                try (ResultSet set = statement.executeQuery()) {
                    while (set.next()) {
                        if (column.equalsIgnoreCase(set.getString("name"))) {
                            return true;
                        }
                    }
                    return false;
                }
            });
        }
        return exists("SELECT 1 FROM information_schema.COLUMNS WHERE TABLE_SCHEMA = DATABASE() "
                + "AND TABLE_NAME = ? AND COLUMN_NAME = ?", table, column);
    }

    private void ensureColumn(String table, String column, String definition) {
        if (!columnExists(table, column)) {
            executeAndAwait("ALTER TABLE " + table + " ADD COLUMN " + column + " " + definition, PreparedStatement::execute);
        }
    }

    private void ensureIndex(String index, String table, String columns) {
        boolean present = sqlite
                ? exists("SELECT 1 FROM sqlite_master WHERE type = 'index' AND name = ?", index)
                : exists("SELECT 1 FROM information_schema.STATISTICS WHERE TABLE_SCHEMA = DATABASE() "
                + "AND TABLE_NAME = ? AND INDEX_NAME = ?", table, index);
        if (!present) {
            executeAndAwait("CREATE INDEX " + index + " ON " + table + " (" + columns + ")", PreparedStatement::execute);
        }
    }

    private boolean exists(String sql, String... parameters) {
        return db.query(sql, statement -> {
            for (int i = 0; i < parameters.length; i++) {
                statement.setString(i + 1, parameters[i]);
            }
            try (ResultSet set = statement.executeQuery()) {
                return set.next();
            }
        });
    }

    private boolean serverTotalsRowExists() {
        return exists("SELECT 1 FROM " + SERVER_TOTALS + " WHERE server_uuid = ?", serverUuid);
    }

    private int countPlayersWithTotals() {
        return db.query("SELECT COUNT(*) FROM " + PLAYER_TOTALS + " WHERE server_uuid = ?", statement -> {
            statement.setString(1, serverUuid);
            try (ResultSet set = statement.executeQuery()) {
                return set.next() ? set.getInt(1) : 0;
            }
        });
    }

    /** Recomputes this server's totals from its event log, all in one transaction. */
    private void rebuildTotalsFromEventLog() {
        String rebuildPlayers = "INSERT INTO " + PLAYER_TOTALS
                + " (server_uuid, uuid, spawned_nearby, provocations, location_misses,"
                + " first_spawned_at, last_spawned_at, first_provoked_at, last_provoked_at, last_miss_at, git_commit, git_dirty)"
                + " SELECT server_uuid, uuid,"
                + " SUM(CASE WHEN event_type = 'SPAWN_SUCCESS' THEN 1 ELSE 0 END),"
                + " SUM(CASE WHEN event_type = 'PROVOCATION' THEN 1 ELSE 0 END),"
                + " SUM(CASE WHEN event_type = 'LOCATION_PICK_MISS' THEN 1 ELSE 0 END),"
                + " MIN(CASE WHEN event_type = 'SPAWN_SUCCESS' THEN at_millis END),"
                + " MAX(CASE WHEN event_type = 'SPAWN_SUCCESS' THEN at_millis END),"
                + " MIN(CASE WHEN event_type = 'PROVOCATION' THEN at_millis END),"
                + " MAX(CASE WHEN event_type = 'PROVOCATION' THEN at_millis END),"
                + " MAX(CASE WHEN event_type = 'LOCATION_PICK_MISS' THEN at_millis END),"
                + " ?, ?"
                + " FROM " + EVENTS
                + " WHERE server_uuid = ? AND uuid IS NOT NULL"
                + " GROUP BY server_uuid, uuid"
                + " HAVING SUM(CASE WHEN event_type IN ('SPAWN_SUCCESS', 'PROVOCATION', 'LOCATION_PICK_MISS') THEN 1 ELSE 0 END) > 0";
        String rebuildServer = "INSERT INTO " + SERVER_TOTALS
                + " (server_uuid, spawns, vetoed, provocations, location_misses, calmed_down,"
                + " plugin_warnings, plugin_errors, git_commit, git_dirty)"
                + " SELECT ?,"
                + " COALESCE(SUM(CASE WHEN event_type = 'SPAWN_SUCCESS' THEN 1 ELSE 0 END), 0),"
                + " COALESCE(SUM(CASE WHEN event_type = 'SPAWN_VETOED' THEN 1 ELSE 0 END), 0),"
                + " COALESCE(SUM(CASE WHEN event_type = 'PROVOCATION' THEN 1 ELSE 0 END), 0),"
                + " COALESCE(SUM(CASE WHEN event_type = 'LOCATION_PICK_MISS' THEN 1 ELSE 0 END), 0),"
                + " COALESCE(SUM(CASE WHEN event_type = 'PROVOCATION_EXPIRED' THEN 1 ELSE 0 END), 0),"
                + " COALESCE(SUM(CASE WHEN event_type = 'PLUGIN_WARNING' THEN 1 ELSE 0 END), 0),"
                + " COALESCE(SUM(CASE WHEN event_type = 'PLUGIN_ERROR' THEN 1 ELSE 0 END), 0),"
                + " ?, ?"
                + " FROM " + EVENTS + " WHERE server_uuid = ?";

        executeAndAwait("DELETE FROM " + PLAYER_TOTALS + " WHERE server_uuid = ?", statement -> {
            Connection connection = statement.getConnection();
            try {
                statement.setString(1, serverUuid);
                statement.executeUpdate();
                try (PreparedStatement players = connection.prepareStatement(rebuildPlayers)) {
                    players.setString(1, buildCommit);
                    players.setBoolean(2, buildDirty);
                    players.setString(3, serverUuid);
                    players.executeUpdate();
                }
                try (PreparedStatement server = connection.prepareStatement(rebuildServer)) {
                    server.setString(1, serverUuid);
                    server.setString(2, buildCommit);
                    server.setBoolean(3, buildDirty);
                    server.setString(4, serverUuid);
                    server.executeUpdate();
                }
            } catch (SQLException | RuntimeException failure) {
                rollbackQuietly(connection);
                throw failure;
            }
        });
    }

    // =====================================================================
    // Writes
    // =====================================================================

    /**
     * Writes a batch of events and folds them into the lifetime totals, as
     * one transaction: either all of it lands or none of it does (so the
     * writer can retry the batch without double counting).
     *
     * @throws IllegalStateException if the batch was not written.
     */
    @Override
    public void writeBatch(List<PhantomEvent> batch) {
        if (batch.isEmpty()) {
            return;
        }
        Map<UUID, PlayerDelta> playerDeltas = new HashMap<>();
        ServerDelta serverDelta = new ServerDelta();
        for (PhantomEvent event : batch) {
            serverDelta.add(event);
            if (event.playerId() != null) {
                PlayerDelta delta = playerDeltas.computeIfAbsent(event.playerId(), id -> new PlayerDelta());
                delta.add(event);
            }
        }
        playerDeltas.values().removeIf(PlayerDelta::isEmpty);

        String insertEvent = "INSERT INTO " + EVENTS + " (server_uuid, " + EVENT_COLUMNS + ")"
                + " VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)";

        executeAndAwait(insertEvent, statement -> {
            Connection connection = statement.getConnection();
            try {
                for (PhantomEvent event : batch) {
                    bindEvent(statement, event);
                    statement.addBatch();
                }
                statement.executeBatch();

                if (!playerDeltas.isEmpty()) {
                    try (PreparedStatement upsert = connection.prepareStatement(upsertPlayerTotalsSql())) {
                        for (Map.Entry<UUID, PlayerDelta> entry : playerDeltas.entrySet()) {
                            entry.getValue().bind(upsert, serverUuid, entry.getKey());
                            upsert.addBatch();
                        }
                        upsert.executeBatch();
                    }
                }

                try (PreparedStatement upsert = connection.prepareStatement(upsertServerTotalsSql())) {
                    serverDelta.bind(upsert, serverUuid);
                    upsert.executeUpdate();
                }
            } catch (SQLException | RuntimeException failure) {
                rollbackQuietly(connection);
                throw failure;
            }
        });
    }

    private void bindEvent(PreparedStatement statement, PhantomEvent event) throws SQLException {
        statement.setString(1, serverUuid);
        statement.setString(2, event.type().name());
        setNullableString(statement, 3, event.playerId() != null ? event.playerId().toString() : null);
        setNullableString(statement, 4, truncate(event.playerName(), 36));
        statement.setLong(5, event.atMillis());
        setNullableString(statement, 6, truncate(event.worldName(), 64));
        setNullableInt(statement, 7, event.x());
        setNullableInt(statement, 8, event.y());
        setNullableInt(statement, 9, event.z());
        setNullableString(statement, 10, truncate(event.surfaceMaterial(), 64));
        setNullableString(statement, 11, truncate(event.causeLabel(), 255));
        if (event.rollValue() != null) {
            statement.setDouble(12, event.rollValue());
        } else {
            statement.setNull(12, Types.DOUBLE);
        }
        statement.setString(13, BuildInfo.toShortHash(event.gitCommitAbbrev()));
        statement.setBoolean(14, event.gitDirty());
    }

    /** Adds to the counters; keeps the earliest "first" and the latest "last" timestamps. */
    private String upsertPlayerTotalsSql() {
        String insert = "INSERT INTO " + PLAYER_TOTALS
                + " (server_uuid, uuid, spawned_nearby, provocations, location_misses,"
                + " first_spawned_at, last_spawned_at, first_provoked_at, last_provoked_at, last_miss_at, git_commit, git_dirty)"
                + " VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)";
        return insert + upsertClause("server_uuid, uuid",
                sum("spawned_nearby"), sum("provocations"), sum("location_misses"),
                earliest("first_spawned_at"), latest("last_spawned_at"),
                earliest("first_provoked_at"), latest("last_provoked_at"),
                latest("last_miss_at"), replace("git_commit"), replace("git_dirty"));
    }

    private String upsertServerTotalsSql() {
        String insert = "INSERT INTO " + SERVER_TOTALS
                + " (server_uuid, spawns, vetoed, provocations, location_misses, calmed_down,"
                + " plugin_warnings, plugin_errors, git_commit, git_dirty)"
                + " VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?)";
        return insert + upsertClause("server_uuid",
                sum("spawns"), sum("vetoed"), sum("provocations"), sum("location_misses"), sum("calmed_down"),
                sum("plugin_warnings"), sum("plugin_errors"),
                replace("git_commit"), replace("git_dirty"));
    }

    /** SQLite (3.24+) and MySQL/MariaDB spell "insert or merge" differently. */
    private String upsertClause(String keyColumns, String... assignments) {
        return (sqlite ? " ON CONFLICT(" + keyColumns + ") DO UPDATE SET " : " ON DUPLICATE KEY UPDATE ")
                + String.join(", ", assignments);
    }

    /** The value this row is trying to insert, in the current dialect. */
    private String incoming(String column) {
        return sqlite ? "excluded." + column : "VALUES(" + column + ")";
    }

    private String sum(String column) {
        return column + " = " + column + " + " + incoming(column);
    }

    /** The row takes the incoming value: used for the build that last updated it. */
    private String replace(String column) {
        return column + " = " + incoming(column);
    }

    private String earliest(String column) {
        return column + " = " + pick(sqlite ? "MIN" : "LEAST", column);
    }

    private String latest(String column) {
        return column + " = " + pick(sqlite ? "MAX" : "GREATEST", column);
    }

    /** MIN/MAX (LEAST/GREATEST) of the stored and incoming values, where either may be NULL ("never"). */
    private String pick(String function, String column) {
        String in = incoming(column);
        return function + "(COALESCE(" + column + ", " + in + "), COALESCE(" + in + ", " + column + "))";
    }

    // =====================================================================
    // Maintenance (retention and Plan's data-removal commands)
    // =====================================================================

    /** Deletes this server's events older than {@code cutoffMillis}. Lifetime totals are kept. */
    int pruneEventsOlderThan(long cutoffMillis) {
        AtomicInteger deleted = new AtomicInteger();
        executeAndAwait("DELETE FROM " + EVENTS + " WHERE server_uuid = ? AND at_millis < ?", statement -> {
            statement.setString(1, serverUuid);
            statement.setLong(2, cutoffMillis);
            deleted.set(statement.executeUpdate());
        });
        return deleted.get();
    }

    /**
     * Plan removed a player ({@code /plan db remove}): remove their rows on
     * every server, like Plan does. Fire-and-forget: Plan may call this from
     * its own transaction thread, and waiting there for our transaction
     * (queued on that same single thread) would deadlock.
     */
    void deletePlayerAsync(UUID playerId) {
        db.execute("DELETE FROM " + EVENTS + " WHERE uuid = ?", statement -> {
            Connection connection = statement.getConnection();
            try {
                statement.setString(1, playerId.toString());
                statement.executeUpdate();
                try (PreparedStatement totals = connection.prepareStatement("DELETE FROM " + PLAYER_TOTALS + " WHERE uuid = ?")) {
                    totals.setString(1, playerId.toString());
                    totals.executeUpdate();
                }
            } catch (SQLException | RuntimeException failure) {
                rollbackQuietly(connection);
                throw failure;
            }
        });
    }

    /** Plan cleared its whole database ({@code /plan db clear}): clear ours too. Fire-and-forget, as above. */
    void deleteEverythingAsync() {
        db.execute("DELETE FROM " + EVENTS, statement -> {
            Connection connection = statement.getConnection();
            try {
                statement.executeUpdate();
                for (String table : List.of(PLAYER_TOTALS, SERVER_TOTALS)) {
                    try (PreparedStatement clear = connection.prepareStatement("DELETE FROM " + table)) {
                        clear.executeUpdate();
                    }
                }
            } catch (SQLException | RuntimeException failure) {
                rollbackQuietly(connection);
                throw failure;
            }
        });
    }

    // =====================================================================
    // Reads
    // =====================================================================

    /** Lifetime numbers for one player on this server. Timestamps are epoch millis, 0 meaning "never". */
    record PlayerTotals(long spawnedNearby, long provocations, long locationMisses,
                        long firstSpawnedAt, long lastSpawnedAt, long firstProvokedAt, long lastProvokedAt) {
        static final PlayerTotals NONE = new PlayerTotals(0, 0, 0, 0, 0, 0, 0);
    }

    /** Lifetime numbers for this server, including the plugin's own logged warnings and errors. */
    record ServerTotals(long spawns, long vetoed, long provocations, long locationMisses, long calmedDown,
                        long pluginWarnings, long pluginErrors) {
        static final ServerTotals NONE = new ServerTotals(0, 0, 0, 0, 0, 0, 0);
    }

    PlayerTotals loadPlayerTotals(UUID playerId) {
        String sql = "SELECT spawned_nearby, provocations, location_misses, first_spawned_at, last_spawned_at,"
                + " first_provoked_at, last_provoked_at FROM " + PLAYER_TOTALS + " WHERE server_uuid = ? AND uuid = ?";
        return db.query(sql, statement -> {
            statement.setString(1, serverUuid);
            statement.setString(2, playerId.toString());
            try (ResultSet set = statement.executeQuery()) {
                if (!set.next()) {
                    return PlayerTotals.NONE;
                }
                // getLong maps SQL NULL ("never") to 0.
                return new PlayerTotals(set.getLong(1), set.getLong(2), set.getLong(3),
                        set.getLong(4), set.getLong(5), set.getLong(6), set.getLong(7));
            }
        });
    }

    ServerTotals loadServerTotals() {
        String sql = "SELECT spawns, vetoed, provocations, location_misses, calmed_down, plugin_warnings, plugin_errors"
                + " FROM " + SERVER_TOTALS + " WHERE server_uuid = ?";
        return db.query(sql, statement -> {
            statement.setString(1, serverUuid);
            try (ResultSet set = statement.executeQuery()) {
                if (!set.next()) {
                    return ServerTotals.NONE;
                }
                return new ServerTotals(set.getLong(1), set.getLong(2), set.getLong(3), set.getLong(4), set.getLong(5),
                        set.getLong(6), set.getLong(7));
            }
        });
    }

    /** This player's most recent events on this server, newest first. */
    List<PhantomEvent> loadRecentEventsForPlayer(UUID playerId, int limit) {
        String sql = "SELECT " + EVENT_COLUMNS + " FROM " + EVENTS
                + " WHERE server_uuid = ? AND uuid = ? ORDER BY at_millis DESC, id DESC LIMIT " + Math.max(1, limit);
        return db.query(sql, statement -> {
            statement.setString(1, serverUuid);
            statement.setString(2, playerId.toString());
            return readEvents(statement);
        });
    }

    /**
     * This server's most recent phantom activity (every player, plus
     * unattributed events), newest first. Plugin warnings/errors are left
     * out: see {@link #loadRecentPluginProblems}.
     */
    List<PhantomEvent> loadRecentServerEvents(int limit) {
        String sql = "SELECT " + EVENT_COLUMNS + " FROM " + EVENTS
                + " WHERE server_uuid = ? AND event_type NOT IN " + PLUGIN_PROBLEM_TYPES
                + " ORDER BY at_millis DESC, id DESC LIMIT " + Math.max(1, limit);
        return db.query(sql, statement -> {
            statement.setString(1, serverUuid);
            return readEvents(statement);
        });
    }

    /** The plugin's own most recent warnings and errors on this server, newest first. */
    List<PhantomEvent> loadRecentPluginProblems(int limit) {
        String sql = "SELECT " + EVENT_COLUMNS + " FROM " + EVENTS
                + " WHERE server_uuid = ? AND event_type IN " + PLUGIN_PROBLEM_TYPES
                + " ORDER BY at_millis DESC, id DESC LIMIT " + Math.max(1, limit);
        return db.query(sql, statement -> {
            statement.setString(1, serverUuid);
            return readEvents(statement);
        });
    }

    /** Rows currently in this server's event log (for /ap plan). */
    long countStoredEvents() {
        return db.query("SELECT COUNT(*) FROM " + EVENTS + " WHERE server_uuid = ?", statement -> {
            statement.setString(1, serverUuid);
            try (ResultSet set = statement.executeQuery()) {
                return set.next() ? set.getLong(1) : 0L;
            }
        });
    }

    /** A player's current name from Plan's own records, for events logged while they were offline. */
    Optional<String> lookupPlayerName(UUID playerId) {
        try {
            return db.getCommonQueries().fetchNameOf(playerId);
        } catch (RuntimeException unavailable) {
            return Optional.empty();
        }
    }

    private static List<PhantomEvent> readEvents(PreparedStatement statement) throws SQLException {
        List<PhantomEvent> events = new ArrayList<>();
        try (ResultSet set = statement.executeQuery()) {
            while (set.next()) {
                PhantomEvent.Type type;
                try {
                    type = PhantomEvent.Type.valueOf(set.getString("event_type"));
                } catch (IllegalArgumentException fromANewerBuild) {
                    continue; // Logged by a newer plugin build sharing this database; skip rather than fail the whole table.
                }
                String uuid = set.getString("uuid");
                events.add(new PhantomEvent(
                        type,
                        uuid != null ? UUID.fromString(uuid) : null,
                        set.getString("player_name"),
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

    // =====================================================================
    // Plumbing
    // =====================================================================

    /**
     * Runs a write through Plan's transaction queue and waits for it,
     * throwing if it didn't fully happen.
     *
     * <p>Plan's future can't tell us that (it completes normally on failure),
     * so the callback flips {@code state} to DONE as its last step. If we time
     * out while the work is still queued, we cancel it (the callback sees
     * CANCELLED and does nothing), so a later retry can never double-apply it.
     * If it's already running, we wait for it to finish.
     */
    private void executeAndAwait(String sql, QueryService.ThrowingConsumer<PreparedStatement> work) {
        final int queuedState = 0;
        final int runningState = 1;
        final int doneState = 2;
        final int cancelledState = 3;
        AtomicInteger state = new AtomicInteger(queuedState);

        Future<?> future = db.execute(sql, statement -> {
            if (!state.compareAndSet(queuedState, runningState)) {
                return; // We gave up waiting before it started.
            }
            work.accept(statement);
            state.set(doneState);
        });

        try {
            future.get(WRITE_WAIT_SECONDS, TimeUnit.SECONDS);
        } catch (TimeoutException timeout) {
            if (state.compareAndSet(queuedState, cancelledState)) {
                throw new IllegalStateException("Plan's database queue is backed up; gave up waiting for: " + firstWords(sql));
            }
            awaitRunningWrite(future);
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            state.compareAndSet(queuedState, cancelledState);
            throw new IllegalStateException("Interrupted while waiting for Plan's database", interrupted);
        } catch (ExecutionException failed) {
            throw new IllegalStateException("Plan's database failed: " + firstWords(sql), failed.getCause());
        }

        if (state.get() != doneState) {
            throw new IllegalStateException("Plan's database rejected: " + firstWords(sql)
                    + " (the cause is in Plan's error log, plugins/Plan/logs)");
        }
    }

    private static void awaitRunningWrite(Future<?> future) {
        try {
            future.get();
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException("Interrupted while waiting for Plan's database", interrupted);
        } catch (ExecutionException failed) {
            throw new IllegalStateException("Plan's database failed", failed.getCause());
        }
    }

    private static String firstWords(String sql) {
        return sql.length() <= 60 ? sql : sql.substring(0, 60) + "...";
    }

    private static void rollbackQuietly(Connection connection) {
        try {
            if (connection != null && !connection.getAutoCommit()) {
                connection.rollback();
            }
        } catch (SQLException ignored) {
            // The original failure is what matters; Plan logs it.
        }
    }

    private static String truncate(String value, int maxLength) {
        return value == null || value.length() <= maxLength ? value : value.substring(0, maxLength);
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

    private static void setNullableLong(PreparedStatement statement, int index, Long value) throws SQLException {
        if (value != null) {
            statement.setLong(index, value);
        } else {
            statement.setNull(index, Types.BIGINT);
        }
    }

    private static Integer getNullableInt(ResultSet set, String column) throws SQLException {
        int value = set.getInt(column);
        return set.wasNull() ? null : value;
    }

    private static Double getNullableDouble(ResultSet set, String column) throws SQLException {
        double value = set.getDouble(column);
        return set.wasNull() ? null : value;
    }

    /** One player's share of a batch, folded into their totals row. */
    private static final class PlayerDelta {
        long spawned;
        long provocations;
        long misses;
        Long firstSpawn;
        Long lastSpawn;
        Long firstProvoke;
        Long lastProvoke;
        Long lastMiss;
        String gitCommit;
        boolean gitDirty;

        void add(PhantomEvent event) {
            long at = event.atMillis();
            switch (event.type()) {
                case SPAWN_SUCCESS -> {
                    spawned++;
                    firstSpawn = firstSpawn == null ? at : Math.min(firstSpawn, at);
                    lastSpawn = lastSpawn == null ? at : Math.max(lastSpawn, at);
                }
                case PROVOCATION -> {
                    provocations++;
                    firstProvoke = firstProvoke == null ? at : Math.min(firstProvoke, at);
                    lastProvoke = lastProvoke == null ? at : Math.max(lastProvoke, at);
                }
                case LOCATION_PICK_MISS -> {
                    misses++;
                    lastMiss = lastMiss == null ? at : Math.max(lastMiss, at);
                }
                default -> {
                    // Calm-downs, vetoes and plugin problems are logged, but aren't per-player totals.
                    return;
                }
            }
            gitCommit = event.gitCommitAbbrev();
            gitDirty = event.gitDirty();
        }

        boolean isEmpty() {
            return spawned == 0 && provocations == 0 && misses == 0;
        }

        void bind(PreparedStatement statement, String serverUuid, UUID playerId) throws SQLException {
            statement.setString(1, serverUuid);
            statement.setString(2, playerId.toString());
            statement.setLong(3, spawned);
            statement.setLong(4, provocations);
            statement.setLong(5, misses);
            setNullableLong(statement, 6, firstSpawn);
            setNullableLong(statement, 7, lastSpawn);
            setNullableLong(statement, 8, firstProvoke);
            setNullableLong(statement, 9, lastProvoke);
            setNullableLong(statement, 10, lastMiss);
            statement.setString(11, BuildInfo.toShortHash(gitCommit));
            statement.setBoolean(12, gitDirty);
        }
    }

    /** The server's share of a batch. */
    private static final class ServerDelta {
        long spawns;
        long vetoed;
        long provocations;
        long misses;
        long calmedDown;
        long pluginWarnings;
        long pluginErrors;
        String gitCommit;
        boolean gitDirty;

        void add(PhantomEvent event) {
            gitCommit = event.gitCommitAbbrev();
            gitDirty = event.gitDirty();
            switch (event.type()) {
                case SPAWN_SUCCESS -> spawns++;
                case SPAWN_VETOED -> vetoed++;
                case PROVOCATION -> provocations++;
                case LOCATION_PICK_MISS -> misses++;
                case PROVOCATION_EXPIRED -> calmedDown++;
                case PLUGIN_WARNING -> pluginWarnings++;
                case PLUGIN_ERROR -> pluginErrors++;
            }
        }

        void bind(PreparedStatement statement, String serverUuid) throws SQLException {
            statement.setString(1, serverUuid);
            statement.setLong(2, spawns);
            statement.setLong(3, vetoed);
            statement.setLong(4, provocations);
            statement.setLong(5, misses);
            statement.setLong(6, calmedDown);
            statement.setLong(7, pluginWarnings);
            statement.setLong(8, pluginErrors);
            statement.setString(9, BuildInfo.toShortHash(gitCommit));
            statement.setBoolean(10, gitDirty);
        }
    }
}
