package com.anarchyphantoms.phantomcontrol;

import com.djrapitops.plan.capability.CapabilityService;
import com.djrapitops.plan.extension.Caller;
import com.djrapitops.plan.extension.DataExtension;
import com.djrapitops.plan.extension.ExtensionService;
import com.djrapitops.plan.extension.builder.ExtensionDataBuilder;
import com.djrapitops.plan.query.QueryService;
import org.bukkit.Location;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockbukkit.mockbukkit.entity.PlayerMock;

import java.lang.reflect.Field;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.BooleanSupplier;
import java.util.function.Consumer;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assertions.fail;

/**
 * End-to-end lifecycle of the Plan integration inside a MockBukkit server,
 * with {@link FakePlanDatabase} standing in for Plan: startup, logging,
 * {@code /plan reload}, Plan's data-removal command, and shutdown.
 *
 * <p>Plan's API finds its services through static holders, which this test
 * fills (and empties afterwards) by reflection.
 */
class PlanHookTest extends PluginTestBase {

    private static final UUID SERVER = UUID.fromString("00000000-0000-0000-0000-00000000000a");

    private FakePlanDatabase database;
    private FakeExtensionService extensions;
    private final List<Consumer<Boolean>> planEnableListeners = new ArrayList<>();
    private List<Consumer<Boolean>> originalListeners;
    private PlanHook hook;

    /** Records registrations, and hands out a Caller that counts refresh requests. */
    private static final class FakeExtensionService implements ExtensionService {
        final List<DataExtension> registered = new ArrayList<>();
        final List<DataExtension> unregistered = new ArrayList<>();
        final AtomicInteger serverRefreshes = new AtomicInteger();

        @Override
        public Optional<Caller> register(DataExtension extension) {
            registered.add(extension);
            return Optional.of(new Caller() {
                @Override
                public void updatePlayerData(UUID playerUUID, String playerName) {
                }

                @Override
                public void updateServerData() {
                    serverRefreshes.incrementAndGet();
                }
            });
        }

        @Override
        public ExtensionDataBuilder newExtensionDataBuilder(DataExtension extension) {
            throw new UnsupportedOperationException();
        }

        @Override
        public void unregister(DataExtension extension) {
            unregistered.add(extension);
        }
    }

    @BeforeEach
    void installFakePlan() throws Exception {
        database = new FakePlanDatabase();
        extensions = new FakeExtensionService();
        setHolder(ExtensionService.class, extensions);
        originalListeners = enableListeners().getAndSet(planEnableListeners);
    }

    @AfterEach
    void removeFakePlan() throws Exception {
        if (hook != null) {
            hook.shutdown();
        }
        setHolder(QueryService.class, null);
        setHolder(ExtensionService.class, null);
        enableListeners().set(originalListeners);
        database.close();
    }

    @Test
    void logsEventsAndSurvivesAPlanReloadAndShutdown() throws Exception {
        FakePlanDatabase.Service firstPlan = database.newService(SERVER);
        setHolder(QueryService.class, firstPlan);
        hook = new PlanHook(plugin, plugin.getStatsTracker());

        assertTrue(hook.enable());
        awaitTrue(() -> statusContains("State: Connected"), "storage setup");
        assertEquals(1, extensions.registered.size());
        assertTrue(extensions.serverRefreshes.get() >= 1, "Plan is asked to refresh the panel once storage is ready");

        PlayerMock player = server.addPlayer();
        Location at = new Location(endWorld, 3, 70, 3);
        plugin.getStatsTracker().recordProvocation(player, at, "attacked by player " + player.getName());
        awaitTrue(() -> storedEvents() == 1, "the first event to be written");
        String build = plugin.getBuildInfo().getCommitAbbrev();
        assertEquals(7, build.length());
        assertEquals(1, database.count("SELECT COUNT(*) FROM " + PlanStatsRepository.EVENTS + " WHERE git_commit = ?", build),
                "Rows are stamped with the running plugin's own 7-character build hash");
        assertEquals(1, database.count("SELECT COUNT(*) FROM " + PlanStatsRepository.PLAYER_TOTALS + " WHERE git_commit = ?", build));
        assertTrue(statusContains("Rows are stamped with build: " + build));
        assertEquals(1, database.count("SELECT provocations FROM " + PlanStatsRepository.PLAYER_TOTALS + " WHERE uuid = ?",
                player.getUniqueId().toString()));

        // /plan reload: Plan disables, events keep happening, Plan comes back
        // with a brand-new QueryService.
        planEnableListeners.forEach(listener -> listener.accept(false));
        plugin.getStatsTracker().recordProvocation(player, at, "attacked by player " + player.getName());
        FakePlanDatabase.Service reloadedPlan = database.newService(SERVER);
        setHolder(QueryService.class, reloadedPlan);
        int callsToDeadPlan = firstPlan.executeCalls;
        planEnableListeners.forEach(listener -> listener.accept(true));

        awaitTrue(() -> storedEvents() == 2, "the event buffered during the reload to be written");
        assertEquals(callsToDeadPlan, firstPlan.executeCalls, "Nothing may be sent to Plan's old, closed instance");
        assertEquals(2, extensions.registered.size(), "The panel is re-registered after the reload");

        // /plan db remove <player>
        reloadedPlan.playerRemoveSubscribers.forEach(subscriber -> subscriber.accept(player.getUniqueId()));
        database.awaitQueuedWrites();
        assertEquals(0, storedEvents());

        // Shutdown writes what's still buffered instead of losing it.
        plugin.getStatsTracker().recordProvocation(player, at, "attacked by player " + player.getName());
        hook.shutdown();
        hook = null;
        assertEquals(1, storedEvents());
        assertEquals(1, extensions.unregistered.size());
        assertTrue(database.planErrors.isEmpty(), "Plan must not have logged errors: " + database.planErrors);
    }

    @Test
    void eventsWaitUntilPlanCanTakeThem() throws Exception {
        // Keeps the "waiting" count to the one phantom event: the setup
        // failure warning would otherwise be waiting too (see the next test).
        plugin.getSettings().setPlanErrorLoggingEnabled(false);
        // Plan is enabled but hasn't been assigned a server UUID yet, so
        // storage setup can't finish.
        setHolder(QueryService.class, database.newService(null));
        hook = new PlanHook(plugin, plugin.getStatsTracker());
        hook.enable();
        awaitTrue(() -> statusContains("Storage setup failed"), "the failed setup");

        PlayerMock player = server.addPlayer();
        plugin.getStatsTracker().recordLocationPickMiss(player);
        server.getScheduler().performTicks(200);
        assertTrue(statusContains("1 waiting"), String.join("\n", hook.statusLines()));

        setHolder(QueryService.class, database.newService(SERVER));
        planEnableListeners.forEach(listener -> listener.accept(true));

        awaitTrue(() -> storedEvents() == 1, "the waiting event to be written");
    }

    @Test
    void thePluginsOwnWarningsAreStoredIncludingTheOutageThatDelayedThem() throws Exception {
        // Storage setup fails at first, which logs a warning; that warning
        // waits in the buffer like any other event.
        setHolder(QueryService.class, database.newService(null));
        hook = new PlanHook(plugin, plugin.getStatsTracker());
        hook.enable();
        awaitTrue(() -> statusContains("Storage setup failed"), "the failed setup");

        setHolder(QueryService.class, database.newService(SERVER));
        planEnableListeners.forEach(listener -> listener.accept(true));
        awaitTrue(() -> storedProblems("PLUGIN_WARNING", "Plan event storage setup failed%") == 1,
                "the setup-failure warning to be written once Plan was back");

        plugin.getLogger().log(java.util.logging.Level.SEVERE, "Test failure", new IllegalStateException("boom"));
        awaitTrue(() -> storedProblems("PLUGIN_ERROR", "Test failure | IllegalStateException: boom%") == 1,
                "a logged error to be written");

        String build = plugin.getBuildInfo().getCommitAbbrev();
        assertEquals(2, database.count("SELECT COUNT(*) FROM " + PlanStatsRepository.EVENTS
                + " WHERE event_type LIKE 'PLUGIN_%' AND git_commit = ? AND uuid IS NULL", build));
        assertEquals(1, database.count("SELECT plugin_errors FROM " + PlanStatsRepository.SERVER_TOTALS));
        assertEquals(1, database.count("SELECT plugin_warnings FROM " + PlanStatsRepository.SERVER_TOTALS));
    }

    /** Phantom activity rows only, so a plugin warning logged along the way doesn't change the count. */
    private long storedEvents() {
        try {
            return database.count("SELECT COUNT(*) FROM " + PlanStatsRepository.EVENTS + " WHERE event_type NOT LIKE 'PLUGIN_%'");
        } catch (Exception tableNotThereYet) {
            return -1;
        }
    }

    private long storedProblems(String type, String messagePattern) {
        try {
            return database.count("SELECT COUNT(*) FROM " + PlanStatsRepository.EVENTS
                    + " WHERE event_type = ? AND cause_label LIKE ?", type, messagePattern);
        } catch (Exception tableNotThereYet) {
            return -1;
        }
    }

    private boolean statusContains(String text) {
        return hook.statusLines().stream().anyMatch(line -> line.contains(text));
    }

    /** Advances the server's clock (which drives PlanHook's async task) until the condition holds. */
    private void awaitTrue(BooleanSupplier condition, String what) throws InterruptedException {
        long deadline = System.currentTimeMillis() + 10_000;
        while (System.currentTimeMillis() < deadline) {
            server.getScheduler().performTicks(100);
            if (condition.getAsBoolean()) {
                return;
            }
            Thread.sleep(25);
        }
        fail("Timed out waiting for " + what + ". Status:\n" + String.join("\n", hook.statusLines()));
    }

    private static void setHolder(Class<?> service, Object instance) throws Exception {
        Class<?> holder = Class.forName(service.getName() + "$Holder");
        Field field = holder.getDeclaredField("service");
        field.setAccessible(true);
        @SuppressWarnings("unchecked")
        AtomicReference<Object> reference = (AtomicReference<Object>) field.get(null);
        reference.set(instance);
    }

    @SuppressWarnings("unchecked")
    private static AtomicReference<List<Consumer<Boolean>>> enableListeners() throws Exception {
        Field field = CapabilityService.ListHolder.class.getDeclaredField("enableListeners");
        field.setAccessible(true);
        return (AtomicReference<List<Consumer<Boolean>>>) field.get(null);
    }
}
