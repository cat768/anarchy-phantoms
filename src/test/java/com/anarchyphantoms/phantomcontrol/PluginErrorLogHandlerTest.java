package com.anarchyphantoms.phantomcontrol;

import org.bukkit.configuration.file.YamlConfiguration;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockbukkit.mockbukkit.entity.PlayerMock;

import java.io.File;
import java.nio.file.Files;
import java.util.Arrays;
import java.util.List;
import java.util.logging.Level;
import java.util.logging.Logger;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * {@link PluginErrorLogHandler}, wired up by the real plugin: what gets
 * captured, the on/off switch and {@code /ap errorlog}, and the safety limits.
 */
class PluginErrorLogHandlerTest extends PluginTestBase {

    private PhantomStatsTrackerTest.RecordingSink sink;

    @BeforeEach
    void captureEvents() {
        sink = new PhantomStatsTrackerTest.RecordingSink();
        plugin.getStatsTracker().setPersistenceSink(sink);
    }

    private List<PhantomEvent> problems() {
        return sink.events.stream().filter(event -> event.type().isPluginProblem()).toList();
    }

    @Test
    void warningsAndErrorsBecomeEventsAndInfoDoesNot() {
        plugin.getLogger().info("Just chatting");
        plugin.getLogger().warning("[AnarchyPhantoms] Unknown material in allowed-surface-blocks: STONEE");
        plugin.getLogger().log(Level.SEVERE, "Something broke", new IllegalStateException("boom",
                new java.io.IOException("disk on fire")));

        List<PhantomEvent> problems = problems();
        assertEquals(2, problems.size());

        PhantomEvent warning = problems.get(0);
        assertEquals(PhantomEvent.Type.PLUGIN_WARNING, warning.type());
        assertEquals("Unknown material in allowed-surface-blocks: STONEE", warning.causeLabel(), "Plugin prefix removed");
        assertNull(warning.playerId());
        assertNull(warning.worldName());
        assertEquals(plugin.getBuildInfo().getCommitAbbrev(), warning.gitCommitAbbrev());

        PhantomEvent error = problems.get(1);
        assertEquals(PhantomEvent.Type.PLUGIN_ERROR, error.type());
        assertTrue(error.causeLabel().startsWith(
                "Something broke | IllegalStateException: boom | caused by IOException: disk on fire (PluginErrorLogHandlerTest.java:"),
                error.causeLabel());
    }

    @Test
    void classLoggersInThePackageAreCapturedOnce() {
        Logger.getLogger(PhantomStatsTracker.class.getName()).log(Level.WARNING, "Queue {0} is unhappy", "alpha");

        List<PhantomEvent> problems = problems();
        assertEquals(1, problems.size());
        assertEquals("Queue alpha is unhappy", problems.get(0).causeLabel(), "Parameters are filled in");
    }

    @Test
    void turningItOffStopsRecordingImmediately() {
        plugin.getSettings().setPlanErrorLoggingEnabled(false);
        plugin.getLogger().warning("Not recorded");
        assertTrue(problems().isEmpty());

        plugin.getSettings().setPlanErrorLoggingEnabled(true);
        plugin.getLogger().warning("Recorded");
        assertEquals(1, problems().size());
    }

    @Test
    void aWarningRepeatedEveryTickIsCappedPerMinute() {
        for (int i = 0; i < PluginErrorLogHandler.MAX_EVENTS_PER_MINUTE + 15; i++) {
            plugin.getLogger().warning("Spam " + i);
        }
        assertEquals(PluginErrorLogHandler.MAX_EVENTS_PER_MINUTE, problems().size());
    }

    @Test
    void warningsLoggedWhileRecordingOneAreIgnoredInsteadOfRecursing() {
        plugin.getStatsTracker().setPersistenceSink(event -> {
            sink.onEvent(event);
            plugin.getLogger().warning("Logged by the sink itself");
        });

        plugin.getLogger().warning("Original");

        assertEquals(1, problems().size());
        assertEquals("Original", problems().get(0).causeLabel());
    }

    @Test
    void startupWarningsAreHeldUntilStartAndKeepTheirTime() throws Exception {
        Logger logger = Logger.getAnonymousLogger();
        logger.setUseParentHandlers(false);
        PluginErrorLogHandler handler = new PluginErrorLogHandler(() -> true);
        handler.attach(logger);

        logger.warning("Before the tracker existed");
        long loggedAt = System.currentTimeMillis();
        Thread.sleep(5);
        assertTrue(problems().isEmpty());

        handler.start(plugin.getStatsTracker());

        assertEquals(1, problems().size());
        assertEquals("Before the tracker existed", problems().get(0).causeLabel());
        assertTrue(problems().get(0).atMillis() <= loggedAt, "Keeps the time it was logged, not replayed");
        handler.uninstall();
    }

    @Test
    void disablingThePluginDetachesTheHandler() {
        Logger packageLogger = Logger.getLogger(PluginErrorLogHandler.PACKAGE_LOGGER);
        Logger pluginLogger = plugin.getLogger();
        assertTrue(hasHandler(packageLogger));
        assertTrue(hasHandler(pluginLogger));

        server.getPluginManager().disablePlugin(plugin);

        assertFalse(hasHandler(packageLogger), "A reloaded plugin must not leave its old handler behind");
        assertFalse(hasHandler(pluginLogger));
    }

    private static boolean hasHandler(Logger logger) {
        return Arrays.stream(logger.getHandlers()).anyMatch(handler -> handler instanceof PluginErrorLogHandler);
    }

    // ---- /ap errorlog ----

    @Test
    void theCommandTurnsItOffAndSavesThatToConfig() throws Exception {
        PlayerMock admin = server.addPlayer("Admin");
        admin.setOp(true);

        admin.performCommand("ap errorlog off");

        assertFalse(plugin.getSettings().isPlanErrorLoggingEnabled());
        File configFile = new File(plugin.getDataFolder(), "config.yml");
        assertFalse(YamlConfiguration.loadConfiguration(configFile).getBoolean(PluginSettings.PLAN_LOG_ERRORS_PATH, true));
        String saved = Files.readString(configFile.toPath());
        assertTrue(saved.contains("# How many days of detailed events"), "The file's existing comments are kept");

        // Survives /ap reload, which re-reads the file.
        admin.performCommand("ap reload");
        assertFalse(plugin.getSettings().isPlanErrorLoggingEnabled());

        admin.performCommand("ap errorlog on");
        assertTrue(plugin.getSettings().isPlanErrorLoggingEnabled());
        assertTrue(YamlConfiguration.loadConfiguration(configFile).getBoolean(PluginSettings.PLAN_LOG_ERRORS_PATH, false));
    }

    @Test
    void theCommandAddsTheSettingToAConfigFromBeforeItExisted() throws Exception {
        File configFile = new File(plugin.getDataFolder(), "config.yml");
        Files.writeString(configFile.toPath(), "# hand-written\nplan-integration:\n  enabled: true\n  event-retention-days: 7\n");
        PlayerMock admin = server.addPlayer("Admin");
        admin.setOp(true);

        admin.performCommand("ap errorlog off");

        YamlConfiguration saved = YamlConfiguration.loadConfiguration(configFile);
        assertFalse(saved.getBoolean(PluginSettings.PLAN_LOG_ERRORS_PATH, true));
        assertEquals(7, saved.getInt("plan-integration.event-retention-days"), "Other values are untouched");
        assertTrue(Files.readString(configFile.toPath()).contains("/ap errorlog"), "The new key gets an explanatory comment");
    }

    @Test
    void theCommandIsAdminOnly() {
        PlayerMock regular = server.addPlayer("Regular");
        regular.setOp(false);

        regular.performCommand("ap errorlog off");

        assertTrue(plugin.getSettings().isPlanErrorLoggingEnabled());
    }
}
