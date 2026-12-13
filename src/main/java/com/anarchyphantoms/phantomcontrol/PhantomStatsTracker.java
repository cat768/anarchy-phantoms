package com.anarchyphantoms.phantomcontrol;

import org.bukkit.Location;
import org.bukkit.World;
import org.bukkit.entity.Player;

import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.logging.Level;
import java.util.logging.Logger;

/**
 * The one place gameplay code reports phantom activity. Each {@code record*}
 * method turns raw context from a call site (PhantomEndSpawner,
 * PhantomBehaviorListener, PhantomAggressionTuner, and PluginErrorLogHandler
 * for the plugin's own warnings and errors) into a {@link PhantomEvent}
 * and hands it to the optional {@link StatsPersistenceSink}.
 *
 * <p><b>No lifetime counters live here.</b> When Plan is installed, the
 * totals are kept in Plan's database (see {@link PlanStatsRepository}) and
 * read from there, so they survive restarts, are shared correctly between
 * servers on a network, and don't need every player who ever played loaded
 * into memory at startup. When Plan isn't installed, nothing reads totals,
 * so keeping them in memory would be pure overhead.
 *
 * <p>The only live state is "phantoms active near this player right now",
 * which is a momentary snapshot and meaningless to persist.
 *
 * <p><b>Safety contract:</b> these methods are called from event handlers
 * and per-player scheduler threads (Folia regions included). They never do
 * I/O and never throw: the sink only enqueues (see {@link PhantomEventWriter}),
 * and anything it throws is caught and logged here, so a logging problem can
 * never break spawning or combat.
 */
public final class PhantomStatsTracker {

    private static final Logger LOGGER = Logger.getLogger(PhantomStatsTracker.class.getName());

    /** Minimum gap between repeated "sink failed" log lines, so a broken sink can't flood the console. */
    private static final long SINK_FAILURE_LOG_INTERVAL_MILLIS = 60_000L;

    private final BuildInfo buildInfo;

    /** Live "phantoms within spawn-check radius" per player. Entries are removed on quit / leaving The End. */
    private final ConcurrentHashMap<UUID, Integer> activeNearby = new ConcurrentHashMap<>();

    private volatile StatsPersistenceSink persistenceSink;
    private volatile long lastSinkFailureLogMillis;

    public PhantomStatsTracker(BuildInfo buildInfo) {
        this.buildInfo = buildInfo;
    }

    /** Wires (or with null, clears) where events go. Set by PlanHook only. */
    void setPersistenceSink(StatsPersistenceSink sink) {
        this.persistenceSink = sink;
    }

    /**
     * The End-spawner placed a phantom near {@code nearPlayer} and it survived
     * PhantomSpawnListener's checks.
     *
     * @param surfaceMaterial the surface block below the spawn, e.g. "END_STONE".
     * @param causeLabel      the same cause label the debug output uses.
     * @param roll            the chance roll that let this attempt happen.
     */
    public void recordEndSpawnerSuccess(Player nearPlayer, Location location, String surfaceMaterial, String causeLabel, double roll) {
        publish(PhantomEvent.builder(PhantomEvent.Type.SPAWN_SUCCESS)
                .player(nearPlayer.getUniqueId(), nearPlayer.getName())
                .location(worldNameOf(location), location.getBlockX(), location.getBlockY(), location.getBlockZ())
                .surface(surfaceMaterial)
                .cause(causeLabel)
                .roll(roll));
    }

    /**
     * The End-spawner's world.spawn() was cancelled. Deliberately not
     * attributed to the nearby player: the rejection comes from the spawn
     * rules (or another plugin), not from anything they did. Their name is
     * still in {@code causeLabel}, e.g. "End-spawner near player Notch".
     */
    public void recordEndSpawnerVetoed(Location location, String causeLabel, double roll) {
        publish(PhantomEvent.builder(PhantomEvent.Type.SPAWN_VETOED)
                .location(worldNameOf(location), location.getBlockX(), location.getBlockY(), location.getBlockZ())
                .cause(causeLabel)
                .roll(roll));
    }

    /**
     * The End-spawner sampled every column it's allowed to and found no
     * allowed surface block, so it never attempted a spawn. Different from a
     * veto: a high miss rate points at allowed-surface-blocks / terrain (thin
     * bridges, void-heavy outer islands), not at the spawn rules.
     *
     * <p>Also writes one INFO line to the server log, regardless of debug
     * mode, so a miss leaves a trace even on servers without Plan.
     */
    public void recordLocationPickMiss(Player player) {
        Location at = player.getLocation();
        LOGGER.log(Level.INFO, "[AnarchyPhantoms] End-spawn location pick missed for {0} "
                        + "(no allowed surface block found in any sampled column near {1}, {2}, {3})",
                new Object[]{player.getName(), at.getBlockX(), at.getBlockY(), at.getBlockZ()});

        publish(PhantomEvent.builder(PhantomEvent.Type.LOCATION_PICK_MISS)
                .player(player.getUniqueId(), player.getName())
                .location(worldNameOf(at), at.getBlockX(), at.getBlockY(), at.getBlockZ()));
    }

    /** A passive phantom was just provoked (first hit only; hits on an already-hostile phantom don't count). */
    public void recordProvocation(Player attacker, Location phantomLocation, String causeLabel) {
        publish(PhantomEvent.builder(PhantomEvent.Type.PROVOCATION)
                .player(attacker.getUniqueId(), attacker.getName())
                .location(worldNameOf(phantomLocation), phantomLocation.getBlockX(), phantomLocation.getBlockY(), phantomLocation.getBlockZ())
                .cause(causeLabel));
    }

    /**
     * A provoked phantom calmed down.
     *
     * @param provokerId   the player it was angry at, so the event shows up on
     *                     their timeline next to the provocation; null if unknown.
     * @param provokerName that player's name if known (e.g. they're online), else null.
     */
    public void recordProvocationExpired(Location phantomLocation, String reasonLabel, UUID provokerId, String provokerName) {
        publish(PhantomEvent.builder(PhantomEvent.Type.PROVOCATION_EXPIRED)
                .player(provokerId, provokerName)
                .location(worldNameOf(phantomLocation), phantomLocation.getBlockX(), phantomLocation.getBlockY(), phantomLocation.getBlockZ())
                .cause(reasonLabel));
    }

    /**
     * AnarchyPhantoms logged a warning or error (fed by
     * {@link PluginErrorLogHandler}). Not tied to a player or a place; the
     * build hash stamped on it says which plugin version logged it.
     *
     * @param severe   true for SEVERE, false for WARNING.
     * @param message  the logged text, with any exception summarized.
     * @param atMillis when it was logged (it may be reported a little later,
     *                 e.g. warnings from startup).
     */
    public void recordPluginProblem(boolean severe, String message, long atMillis) {
        publish(PhantomEvent.builder(severe ? PhantomEvent.Type.PLUGIN_ERROR : PhantomEvent.Type.PLUGIN_WARNING)
                .atMillis(atMillis)
                .cause(message));
    }

    /**
     * Updates the live "phantoms near this player" figure. Fed from the count
     * PhantomEndSpawner already takes for its per-player cap, so it costs no
     * extra entity scan.
     */
    public void reportActiveNearby(Player player, int count) {
        activeNearby.put(player.getUniqueId(), Math.max(0, count));
    }

    /** Forgets the live figure when the player quits or leaves The End, so Plan never shows a stale count. */
    public void clearActiveNearby(UUID playerId) {
        activeNearby.remove(playerId);
    }

    /** Phantoms near this player as of the last spawner check, or 0 if they aren't in The End. */
    public long getActivePhantomsNear(UUID playerId) {
        return activeNearby.getOrDefault(playerId, 0);
    }

    private static String worldNameOf(Location location) {
        World world = location.getWorld();
        return world != null ? world.getName() : null;
    }

    private void publish(PhantomEvent.Builder builder) {
        StatsPersistenceSink sink = persistenceSink;
        if (sink == null) {
            return;
        }
        try {
            sink.onEvent(builder.build(buildInfo));
        } catch (RuntimeException sinkFailure) {
            long now = System.currentTimeMillis();
            if (now - lastSinkFailureLogMillis >= SINK_FAILURE_LOG_INTERVAL_MILLIS) {
                lastSinkFailureLogMillis = now;
                LOGGER.log(Level.WARNING, "[AnarchyPhantoms] Could not queue a phantom event for logging; "
                        + "gameplay is unaffected. (Further failures are suppressed for a minute.)", sinkFailure);
            }
        }
    }

    /**
     * Where events go. Implemented by {@link PhantomEventWriter}; kept free of
     * Plan types so this class loads without Plan installed.
     *
     * <p>Called on gameplay threads, so implementations must return
     * immediately and never block on I/O.
     */
    interface StatsPersistenceSink {
        void onEvent(PhantomEvent event);
    }
}
