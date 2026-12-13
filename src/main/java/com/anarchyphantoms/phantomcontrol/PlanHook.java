package com.anarchyphantoms.phantomcontrol;

import com.djrapitops.plan.capability.CapabilityService;
import com.djrapitops.plan.extension.Caller;
import com.djrapitops.plan.extension.ExtensionService;
import com.djrapitops.plan.query.QueryService;
import org.bukkit.entity.Player;

import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.logging.Level;
import java.util.logging.Logger;

/**
 * Owns the whole Plan Player Analytics integration: detecting Plan,
 * registering the panel ({@link AnarchyPhantomsDataExtension}), setting up
 * storage ({@link PlanStatsRepository}), flushing the event buffer
 * ({@link PhantomEventWriter}), retention, and surviving Plan reloads.
 *
 * <h2>Why Plan classes stay in this handful of classes</h2>
 * Plan is a soft dependency. If Plan isn't installed, any class that touches
 * {@code com.djrapitops.plan.*} fails to load. So only PlanHook,
 * PlanStatsRepository and AnarchyPhantomsDataExtension use Plan types, and
 * AnarchyPhantomsPlugin only creates a PlanHook when the Plan plugin is
 * actually present.
 *
 * <h2>Lifecycle</h2>
 * <ol>
 *   <li>{@link #enable()} (main thread, onEnable): checks Plan's
 *       capabilities, starts buffering events immediately, registers the
 *       panel, and kicks off storage setup on an async thread. Nothing here
 *       blocks the server on database I/O: on a first install Plan may still
 *       be migrating its own database for a while.</li>
 *   <li>When storage is ready, the buffered events are written, and Plan is
 *       asked to refresh the panel right away.</li>
 *   <li>Every {@value #TICK_SECONDS}s an async task flushes new events and,
 *       a few times a day, prunes events past the retention period. If setup
 *       failed (e.g. MySQL briefly down), it's retried every minute while
 *       events keep buffering.</li>
 *   <li>{@code /plan reload} replaces Plan's whole internal system, including
 *       its QueryService. Plan's enable listener tells us when; we then bind
 *       a new repository to the new instance (the old one is dead) and
 *       re-register the panel. Events recorded meanwhile wait in the buffer.
 *       Plan delivers that notification asynchronously, sometimes even for
 *       the initial startup, so {@link #connect()} is idempotent.</li>
 *   <li>{@link #shutdown()} (onDisable): writes what's still buffered (Plan
 *       shuts down after us, as we soft-depend on it) and unregisters.</li>
 * </ol>
 *
 * <p>Plan's {@code /plan db remove <player>} and {@code /plan db clear} are
 * honored, so AnarchyPhantoms' rows are deleted along with Plan's.
 */
final class PlanHook {

    /** Everything this integration calls. Checked up front so an older Plan is a clean "not supported" log line, not a stack trace. */
    private static final String[] REQUIRED_CAPABILITIES = {
            "DATA_EXTENSION_VALUES",
            "DATA_EXTENSION_TABLES",
            "DATA_EXTENSION_NOT_READY_EXCEPTION",
            "DATA_EXTENSION_SHOW_IN_PLAYER_TABLE",
            "QUERY_API"
    };

    private static final long TICK_SECONDS = 5L;
    private static final long SETUP_RETRY_MILLIS = TimeUnit.MINUTES.toMillis(1);
    private static final long PRUNE_INTERVAL_MILLIS = TimeUnit.HOURS.toMillis(6);
    private static final long SHUTDOWN_FLUSH_TIMEOUT_MILLIS = 10_000L;

    private final AnarchyPhantomsPlugin plugin;
    private final PhantomStatsTracker tracker;
    private final Logger logger;
    private final PhantomEventWriter writer;
    private final AnarchyPhantomsDataExtension extension;

    private final Object lock = new Object();
    private volatile boolean active;
    /** Whether Plan last told us it's enabled. A disabled Plan keeps its old (closed) QueryService around. */
    private volatile boolean planEnabled = true;
    /** The Plan QueryService we're bound to. Guarded by {@link #lock}. */
    private QueryService connectedService;
    /** Storage for {@link #connectedService}, set once its schema is ready; null otherwise. */
    private volatile PlanStatsRepository readyRepository;
    private volatile Caller caller;

    private final AtomicBoolean setupRunning = new AtomicBoolean();
    private volatile long nextSetupAttemptMillis;
    private volatile long nextPruneMillis;
    private volatile boolean setupFailureReported;

    // For /ap plan.
    private volatile String state = "Starting";
    private volatile String lastSetupError;
    private volatile long readySinceMillis;
    private volatile long lastPruneMillis;
    private volatile int lastPruneDeleted;

    PlanHook(AnarchyPhantomsPlugin plugin, PhantomStatsTracker tracker) {
        this.plugin = plugin;
        this.tracker = tracker;
        this.logger = plugin.getLogger();
        this.writer = new PhantomEventWriter(logger);
        this.extension = new AnarchyPhantomsDataExtension(() -> readyRepository, tracker);
    }

    /** @return false if this Plan build can't be used (already logged). */
    boolean enable() {
        List<String> missing = missingCapabilities();
        if (!missing.isEmpty()) {
            logger.warning("Plan Player Analytics is installed but too old for AnarchyPhantoms' integration "
                    + "(missing " + String.join(", ", missing) + "). Update Plan to enable phantom stats.");
            return false;
        }

        active = true;
        // Buffer from the very first event, even before storage is ready.
        tracker.setPersistenceSink(writer);

        CapabilityService.getInstance().registerEnableListener(this::onPlanEnableChanged);
        connect();

        plugin.getServer().getAsyncScheduler()
                .runAtFixedRate(plugin, task -> tick(), TICK_SECONDS, TICK_SECONDS, TimeUnit.SECONDS);
        return true;
    }

    /** Called by Plan (on Plan's thread) whenever it enables or disables, including /plan reload. */
    private void onPlanEnableChanged(boolean enabled) {
        if (!active) {
            return; // We were disabled; Plan has no way to unregister listeners.
        }
        planEnabled = enabled;
        if (enabled) {
            connect();
        } else {
            synchronized (lock) {
                connectedService = null;
                readyRepository = null;
                caller = null;
                state = "Plan is disabled; buffering events until it's back";
            }
            logger.info("Plan was disabled; phantom events will be buffered until it's enabled again.");
        }
    }

    /** Binds to Plan's current QueryService if it isn't already bound. Safe to call repeatedly from any thread. */
    private void connect() {
        if (!active || !planEnabled) {
            return;
        }
        QueryService service;
        try {
            service = QueryService.getInstance();
        } catch (IllegalStateException notReady) {
            state = "Waiting for Plan to finish enabling";
            return;
        }

        boolean reconnecting;
        synchronized (lock) {
            if (service == connectedService) {
                return;
            }
            reconnecting = connectedService != null;
            connectedService = service;
            readyRepository = null;
            caller = null;
            state = "Setting up storage";
        }
        if (reconnecting) {
            logger.info("Plan was reloaded; reconnecting phantom stats.");
        }

        registerPanel();
        subscribeToPlanDataRemoval(service);
        nextSetupAttemptMillis = 0L;
        startSetup(service);
    }

    private void registerPanel() {
        try {
            caller = ExtensionService.getInstance().register(extension).orElse(null);
            if (caller != null) {
                // CI's smoke test looks for this exact line.
                logger.info("Registered AnarchyPhantoms stats with Plan Player Analytics.");
            } else {
                logger.info("Plan's config has the AnarchyPhantoms extension turned off, so the panel won't show. "
                        + "Phantom events are still logged to Plan's database.");
            }
        } catch (IllegalStateException planNotEnabled) {
            logger.info("Plan isn't enabled yet; the AnarchyPhantoms panel will register when it is.");
        } catch (IllegalArgumentException invalidExtension) {
            logger.log(Level.WARNING, "Plan rejected the AnarchyPhantoms panel (a bug in AnarchyPhantoms; please report it). "
                    + "Events are still logged.", invalidExtension);
        }
    }

    /**
     * Plan can't unsubscribe listeners, and replaces its QueryService on
     * reload, so each callback first checks it still belongs to the service
     * we're bound to and that we're still running.
     */
    private void subscribeToPlanDataRemoval(QueryService service) {
        try {
            service.subscribeToPlayerRemoveEvent(playerId -> {
                PlanStatsRepository repository = repositoryIfCurrent(service);
                if (repository != null) {
                    runSafely("remove phantom stats for player " + playerId, () -> repository.deletePlayerAsync(playerId));
                }
            });
            service.subscribeDataClearEvent(() -> {
                PlanStatsRepository repository = repositoryIfCurrent(service);
                if (repository != null) {
                    runSafely("clear phantom stats", repository::deleteEverythingAsync);
                }
            });
        } catch (RuntimeException unsupported) {
            logger.log(Level.FINE, "Could not subscribe to Plan's data-removal events", unsupported);
        }
    }

    private PlanStatsRepository repositoryIfCurrent(QueryService service) {
        PlanStatsRepository repository = readyRepository;
        return active && repository != null && repository.queryService() == service ? repository : null;
    }

    private void runSafely(String what, Runnable action) {
        try {
            action.run();
        } catch (RuntimeException failure) {
            logger.log(Level.WARNING, "Could not " + what + " in Plan's database.", failure);
        }
    }

    private void startSetup(QueryService service) {
        if (!setupRunning.compareAndSet(false, true)) {
            return;
        }
        try {
            plugin.getServer().getAsyncScheduler().runNow(plugin, task -> runSetup(service));
        } catch (RuntimeException schedulerRefused) {
            // Plugin is being disabled.
            setupRunning.set(false);
        }
    }

    /** Async: create/migrate the schema, then go live. */
    private void runSetup(QueryService service) {
        try {
            UUID serverUuid = service.getServerUUID()
                    .orElseThrow(() -> new IllegalStateException("Plan hasn't assigned this server a UUID yet"));
            BuildInfo build = plugin.getBuildInfo();
            PlanStatsRepository repository = new PlanStatsRepository(service, serverUuid, build.getCommitAbbrev(), build.isDirty());
            PlanStatsRepository.SchemaReport report = repository.initializeSchema();

            synchronized (lock) {
                if (!active || !planEnabled || service != connectedService) {
                    return; // Plan reloaded or we shut down while this was running.
                }
                readyRepository = repository;
                readySinceMillis = System.currentTimeMillis();
                lastSetupError = null;
                state = "Connected";
            }
            setupFailureReported = false;
            nextPruneMillis = 0L; // Prune on the next tick.
            logReady(repository, report);
            refreshPanelNow();
        } catch (RuntimeException | LinkageError failure) {
            if (!active) {
                return; // Shutting down while setup ran; Plan closing its database under us isn't an error.
            }
            nextSetupAttemptMillis = System.currentTimeMillis() + SETUP_RETRY_MILLIS;
            lastSetupError = failure.getMessage() != null ? failure.getMessage() : failure.getClass().getSimpleName();
            state = "Storage setup failed; retrying every minute (events are buffered)";
            if (!setupFailureReported) {
                setupFailureReported = true;
                logger.log(Level.WARNING, "Plan event storage setup failed. Phantom events are buffered in memory and "
                        + "setup is retried every minute; check /ap plan and Plan's own logs.", failure);
            } else {
                logger.log(Level.FINE, "Plan event storage setup failed again", failure);
            }
        } finally {
            setupRunning.set(false);
        }
    }

    private void logReady(PlanStatsRepository repository, PlanStatsRepository.SchemaReport report) {
        StringBuilder line = new StringBuilder("Phantom stats are being logged to Plan's ")
                .append(repository.databaseType()).append(" database (")
                .append(report.playersWithTotals()).append(" player(s) with history; ")
                .append(retentionDescription()).append(").");
        if (report.createdEventLog()) {
            line.append(" Created AnarchyPhantoms' tables.");
        }
        if (report.migratedLegacyLog() || report.legacyRowsClaimed() > 0) {
            line.append(" Upgraded the existing event log (").append(report.legacyRowsClaimed()).append(" event(s) kept).");
        }
        if (report.rebuiltTotals() && !report.createdEventLog()) {
            line.append(" Rebuilt lifetime totals from the event log.");
        }
        logger.info(line.toString());
    }

    /** Ask Plan to pull fresh values now, rather than waiting for its next periodic update. */
    private void refreshPanelNow() {
        Caller current = caller;
        if (current == null) {
            return;
        }
        try {
            current.updateServerData();
            for (Player player : plugin.getServer().getOnlinePlayers()) {
                current.updatePlayerData(player.getUniqueId(), player.getName());
            }
        } catch (RuntimeException ignored) {
            // Purely an optimisation; Plan's periodic update will catch up.
        }
    }

    /** Async, every TICK_SECONDS. */
    private void tick() {
        if (!active) {
            return;
        }
        PlanStatsRepository repository = readyRepository;
        if (repository == null) {
            // Not ready: make sure we're connected (covers a missed enable
            // notification), and retry a failed setup when it's due.
            connect();
            QueryService service;
            synchronized (lock) {
                service = connectedService;
            }
            if (service != null && planEnabled && System.currentTimeMillis() >= nextSetupAttemptMillis) {
                startSetup(service);
            }
            return;
        }

        writer.flush(repository);

        long now = System.currentTimeMillis();
        if (now >= nextPruneMillis) {
            nextPruneMillis = now + PRUNE_INTERVAL_MILLIS;
            prune(repository, now);
        }
    }

    private void prune(PlanStatsRepository repository, long now) {
        int days = plugin.getSettings().getPlanEventRetentionDays();
        if (days <= 0) {
            return;
        }
        try {
            int deleted = repository.pruneEventsOlderThan(now - TimeUnit.DAYS.toMillis(days));
            lastPruneMillis = now;
            lastPruneDeleted = deleted;
            if (deleted > 0) {
                logger.info("Removed " + deleted + " phantom event(s) older than " + days
                        + " day(s) from Plan's database (lifetime totals are kept).");
            }
        } catch (RuntimeException failure) {
            logger.log(Level.WARNING, "Could not remove old phantom events from Plan's database; will try again later.", failure);
        }
    }

    /** onDisable: save what's buffered, then let go of Plan. */
    void shutdown() {
        active = false;
        // Stops the periodic tick and any setup still running. (tick() also
        // does nothing once inactive.)
        plugin.getServer().getAsyncScheduler().cancelTasks(plugin);
        tracker.setPersistenceSink(null);

        PlanStatsRepository repository = readyRepository;
        if (repository != null && writer.pendingCount() > 0) {
            if (!writer.flushBlocking(repository, SHUTDOWN_FLUSH_TIMEOUT_MILLIS) || writer.pendingCount() > 0) {
                logger.warning(writer.pendingCount() + " phantom event(s) could not be saved to Plan's database before shutdown.");
            }
        } else if (writer.pendingCount() > 0) {
            logger.warning(writer.pendingCount() + " phantom event(s) were never saved: Plan's database wasn't available.");
        }
        readyRepository = null;

        try {
            ExtensionService.getInstance().unregister(extension);
        } catch (RuntimeException | LinkageError planAlreadyGone) {
            // Nothing to unregister from.
        }
    }

    /** Human-readable status for /ap plan. Blocks briefly on one COUNT query, so call it off the main thread. */
    List<String> statusLines() {
        List<String> lines = new ArrayList<>();
        PlanStatsRepository repository = readyRepository;
        lines.add("State: " + state);
        BuildInfo build = plugin.getBuildInfo();
        lines.add("Rows are stamped with build: " + build.getCommitAbbrev() + (build.isDirty() ? " (dirty)" : ""));
        if (repository != null) {
            lines.add("Database: Plan's " + repository.databaseType() + " database, connected for "
                    + formatDuration(System.currentTimeMillis() - readySinceMillis));
            try {
                lines.add("Events stored for this server: " + repository.countStoredEvents()
                        + " (" + retentionDescription() + ")");
            } catch (RuntimeException failure) {
                lines.add("Events stored: unavailable (" + failure.getMessage() + ")");
            }
        }
        lines.add("This session: " + writer.writtenCount() + " written, " + writer.pendingCount() + " waiting, "
                + writer.droppedCount() + " dropped");
        long lastFlush = writer.lastSuccessfulFlushMillis();
        if (lastFlush > 0) {
            lines.add("Last write: " + formatDuration(System.currentTimeMillis() - lastFlush) + " ago");
        }
        if (writer.lastError() != null) {
            lines.add("Last write error: " + writer.lastError() + " (" + writer.failedFlushCount() + " failed attempt(s))");
        }
        if (lastSetupError != null) {
            lines.add("Last setup error: " + lastSetupError);
        }
        if (lastPruneMillis > 0) {
            lines.add("Last cleanup: " + Instant.ofEpochMilli(lastPruneMillis) + ", removed " + lastPruneDeleted + " old event(s)");
        }
        lines.add("Panel: " + (caller != null ? "registered (Plan > Plugins > AnarchyPhantoms)" : "not registered"));
        return lines;
    }

    private String retentionDescription() {
        int days = plugin.getSettings().getPlanEventRetentionDays();
        return days > 0 ? "events kept " + days + " day(s)" : "events kept forever";
    }

    private static String formatDuration(long millis) {
        Duration duration = Duration.ofMillis(Math.max(0, millis));
        if (duration.toDays() > 0) {
            return duration.toDays() + "d " + duration.toHoursPart() + "h";
        }
        if (duration.toHours() > 0) {
            return duration.toHours() + "h " + duration.toMinutesPart() + "m";
        }
        if (duration.toMinutes() > 0) {
            return duration.toMinutes() + "m " + duration.toSecondsPart() + "s";
        }
        return duration.toSeconds() + "s";
    }

    private static List<String> missingCapabilities() {
        List<String> missing = new ArrayList<>();
        try {
            CapabilityService capabilities = CapabilityService.getInstance();
            for (String capability : REQUIRED_CAPABILITIES) {
                if (!capabilities.hasCapability(capability)) {
                    missing.add(capability);
                }
            }
        } catch (LinkageError | IllegalStateException tooOld) {
            missing.add("CapabilityService");
        }
        return missing;
    }
}
