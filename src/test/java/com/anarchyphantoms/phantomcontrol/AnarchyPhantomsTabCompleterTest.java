package com.anarchyphantoms.phantomcontrol;

import java.util.List;
import org.bukkit.command.PluginCommand;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockbukkit.mockbukkit.entity.PlayerMock;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

/**
 * Tests for {@link AnarchyPhantomsTabCompleter}, driven through the real
 * registered {@link PluginCommand} so they also prove the completer is
 * wired up in onEnable (not just correct in isolation).
 */
class AnarchyPhantomsTabCompleterTest extends PluginTestBase {

    private PluginCommand command;
    private PlayerMock admin;

    @BeforeEach
    void setUpCommand() {
        command = plugin.getCommand("anarchyphantoms");
        admin = server.addPlayer("Admin");
        admin.setOp(true);
    }

    private List<String> complete(String... args) {
        return command.tabComplete(admin, "ap", args);
    }

    @Test
    void emptyFirstArgSuggestsEverySubcommand() {
        assertEquals(AnarchyPhantomsTabCompleter.SUBCOMMANDS, complete(""));
    }

    @Test
    void firstArgIsFilteredByPrefixCaseInsensitively() {
        assertEquals(List.of("reload", "rollback"), complete("r"));
        assertEquals(List.of("reload", "rollback"), complete("R"));
        assertEquals(List.of("debug"), complete("de"));
    }

    @Test
    void aliasIsOfferedOnlyOncePrimaryNameStopsMatching() {
        assertEquals(List.of("ver"), complete("v"));
        assertEquals(List.of("version"), complete("vers"));
    }

    @Test
    void unknownPrefixAndArgumentlessSubcommandsSuggestNothing() {
        assertTrue(complete("xyz").isEmpty());
        assertTrue(complete("reload", "").isEmpty());
        assertTrue(complete("update", "").isEmpty());
        assertTrue(complete("ver", "").isEmpty());
        assertTrue(complete("help", "").isEmpty());
    }

    @Test
    void neverFallsBackToPlayerNames() {
        // Bukkit's default completer suggests online player names, which is
        // what this command did before it had a completer of its own.
        server.addPlayer("SomeOtherPlayer");
        assertFalse(complete("reload", "").contains("SomeOtherPlayer"));
        assertFalse(complete("debug", "on", "").contains("SomeOtherPlayer"));
    }

    @Test
    void nonAdminsGetNoSuggestions() {
        PlayerMock regular = server.addPlayer("Regular");
        regular.setOp(false);
        assertTrue(command.tabComplete(regular, "ap", new String[] {""}).isEmpty());
        assertTrue(command.tabComplete(regular, "ap", new String[] {"git", ""}).isEmpty());
    }

    @Test
    void debugSuggestsTheStateThatWouldChangeSomethingFirst() {
        plugin.getSettings().setDebugRuntimeOverride(false);
        assertEquals(List.of("on", "off"), complete("debug", ""));

        plugin.getSettings().setDebugRuntimeOverride(true);
        assertEquals(List.of("off", "on"), complete("debug", ""));

        assertEquals(List.of("off"), complete("debug", "of"));
        assertTrue(complete("debug", "on", "").isEmpty());
    }

    @Test
    void errorlogIsSuggestedAndOffersTheStateThatWouldChangeSomethingFirst() {
        assertEquals(List.of("errorlog"), complete("e"));
        assertEquals(List.of("errorlog"), complete("ERR"));

        assertTrue(plugin.getSettings().isPlanErrorLoggingEnabled(), "On by default");
        assertEquals(List.of("off", "on"), complete("errorlog", ""));

        plugin.getSettings().setPlanErrorLoggingEnabled(false);
        assertEquals(List.of("on", "off"), complete("errorlog", ""));

        assertEquals(List.of("on", "off"), complete("errorlog", "o"));
        assertEquals(List.of("off"), complete("errorlog", "of"));
        assertTrue(complete("errorlog", "off", "").isEmpty());
    }

    @Test
    void gitSuggestsItsSubcommands() {
        assertEquals(List.of("info", "history"), complete("git", ""));
        assertEquals(List.of("history"), complete("git", "h"));
        assertTrue(complete("git", "bogus", "").isEmpty());
    }

    @Test
    void gitInfoSuggestsBakedInHashes() {
        List<GitHistory.CommitEntry> entries = plugin.getGitHistory().getEntries();
        assumeTrue(!entries.isEmpty(), "no git history baked into this build");

        List<String> all = complete("git", "info", "");
        assertEquals(entries.size(), all.size());
        assertEquals(entries.get(0).abbrev(), all.get(0));

        GitHistory.CommitEntry newest = entries.get(0);
        assertTrue(complete("git", "info", newest.hash().substring(0, 4)).contains(newest.abbrev()));
        // Typed past the short form: offer the full hash, not a truncation.
        assertEquals(List.of(newest.hash()), complete("git", "info", newest.hash().substring(0, 10)));
    }

    @Test
    void gitHistorySuggestsValidPageNumbers() {
        int count = plugin.getGitHistory().getEntries().size();
        assumeTrue(count > 0, "no git history baked into this build");

        int pages = AnarchyPhantomsPlugin.historyPageCount(count);
        List<String> suggestions = complete("git", "history", "");
        assertEquals(pages, suggestions.size());
        assertEquals("1", suggestions.get(0));
        assertEquals(Integer.toString(pages), suggestions.get(pages - 1));
    }

    @Test
    void rollbackSuggestsHashesExceptTheRunningBuild() {
        List<GitHistory.CommitEntry> entries = plugin.getGitHistory().getEntries();
        assumeTrue(!entries.isEmpty(), "no git history baked into this build");

        List<String> suggestions = complete("rollback", "");
        BuildInfo buildInfo = plugin.getBuildInfo();
        boolean runningBuildInHistory = buildInfo.isLoaded()
                && plugin.getGitHistory().findByHash(buildInfo.getCommitFull()).isPresent();

        assertEquals(entries.size() - (runningBuildInHistory ? 1 : 0), suggestions.size());
        if (runningBuildInHistory) {
            assertFalse(suggestions.contains(buildInfo.getCommitAbbrev()));
        }
    }
}
