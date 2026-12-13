package com.anarchyphantoms.phantomcontrol;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Locale;
import org.bukkit.command.Command;
import org.bukkit.command.CommandSender;
import org.bukkit.command.TabCompleter;

/**
 * Tab completion for {@code /anarchyphantoms} (and its {@code /ap} alias).
 *
 * <p>Without this, Bukkit falls back to suggesting online player names for
 * every argument, which is never a valid input to any subcommand here.
 * This completer mirrors the dispatch in
 * {@link AnarchyPhantomsPlugin#onCommand}: it suggests the subcommands
 * first, then each subcommand's own arguments. Those include the real
 * commit hashes baked into the build for {@code git info} and
 * {@code rollback}, the valid page range for {@code git history}, and
 * on/off for {@code debug} and {@code errorlog}.
 *
 * <p>All matching is a case-insensitive prefix match against what the sender
 * has typed so far. Positions that take no argument, or free text that can't
 * usefully be predicted, return an empty list rather than {@code null}, so
 * Bukkit doesn't fall back to player names there either.
 */
final class AnarchyPhantomsTabCompleter implements TabCompleter {

    /** Primary subcommand names, in the order they're suggested. */
    static final List<String> SUBCOMMANDS = List.of(
            "help", "ver", "git", "plan", "reload", "debug", "errorlog", "update", "rollback");

    /**
     * Aliases accepted by {@link AnarchyPhantomsPlugin#onCommand} but not
     * suggested up front, so the first-level list stays short. An alias is
     * only offered once the typed text no longer matches any primary name,
     * e.g. "vers" offers "version" but "v" offers just "ver".
     */
    private static final List<String> SUBCOMMAND_ALIASES = List.of("version");

    private static final List<String> GIT_SUBCOMMANDS = List.of("info", "history");
    private static final List<String> TOGGLE_STATES = List.of("on", "off");

    private final AnarchyPhantomsPlugin plugin;

    AnarchyPhantomsTabCompleter(AnarchyPhantomsPlugin plugin) {
        this.plugin = plugin;
    }

    @Override
    public List<String> onTabComplete(CommandSender sender, Command command, String alias, String[] args) {
        // Same gate as onCommand: don't reveal subcommands, or the baked-in
        // commit list, to anyone who can't run them.
        if (!sender.hasPermission("anarchyphantoms.admin") || args.length == 0) {
            return Collections.emptyList();
        }

        String sub = args[0].toLowerCase(Locale.ROOT);

        if (args.length == 1) {
            List<String> matches = matchPrefix(SUBCOMMANDS, args[0]);
            if (matches.isEmpty()) {
                matches = matchPrefix(SUBCOMMAND_ALIASES, args[0]);
            }
            return matches;
        }

        switch (sub) {
            case "debug":
                return args.length == 2
                        ? suggestToggle(plugin.getSettings().isDebugEnabled(), args[1])
                        : Collections.emptyList();
            case "errorlog":
                return args.length == 2
                        ? suggestToggle(plugin.getSettings().isPlanErrorLoggingEnabled(), args[1])
                        : Collections.emptyList();
            case "rollback":
                return args.length == 2 ? suggestRollbackHashes(args[1]) : Collections.emptyList();
            case "git":
                return completeGit(args);
            default:
                // help, ver/version, plan, reload, update: they take no arguments.
                return Collections.emptyList();
        }
    }

    /** {@code /ap git [info <hash> | history [page]]} */
    private List<String> completeGit(String[] args) {
        if (args.length == 2) {
            return matchPrefix(GIT_SUBCOMMANDS, args[1]);
        }
        if (args.length == 3) {
            String gitSub = args[1].toLowerCase(Locale.ROOT);
            if (gitSub.equals("info")) {
                return suggestHashes(args[2], null);
            }
            if (gitSub.equals("history")) {
                return suggestHistoryPages(args[2]);
            }
        }
        return Collections.emptyList();
    }

    /**
     * "on"/"off" for {@code debug} and {@code errorlog}, putting the state
     * that would actually change something first, e.g. "off" before "on"
     * while it's already on.
     */
    private static List<String> suggestToggle(boolean currentlyOn, String typed) {
        List<String> ordered = currentlyOn ? List.of("off", "on") : TOGGLE_STATES;
        return matchPrefix(ordered, typed);
    }

    /**
     * Rollback targets come from the baked-in history, minus the commit
     * that's already running, since staging that would be a no-op.
     */
    private List<String> suggestRollbackHashes(String typed) {
        BuildInfo buildInfo = plugin.getBuildInfo();
        String current = buildInfo != null && buildInfo.isLoaded() ? buildInfo.getCommitFull() : null;
        return suggestHashes(typed, current);
    }

    /**
     * Baked-in commit hashes (newest first) matching what's been typed.
     * Suggests the short 7-char form, unless the sender has already typed
     * past it, in which case the full hash is offered so the completion
     * still extends their input instead of truncating it.
     *
     * @param excludeFullHash a full hash to leave out, or null
     */
    private List<String> suggestHashes(String typed, String excludeFullHash) {
        GitHistory history = plugin.getGitHistory();
        if (history == null || !history.isLoaded()) {
            return Collections.emptyList();
        }

        String needle = typed.toLowerCase(Locale.ROOT);
        String excluded = excludeFullHash == null ? null : excludeFullHash.toLowerCase(Locale.ROOT);
        List<String> result = new ArrayList<>();
        for (GitHistory.CommitEntry entry : history.getEntries()) {
            String full = entry.hash().toLowerCase(Locale.ROOT);
            if (full.equals(excluded) || !full.startsWith(needle)) {
                continue;
            }
            String abbrev = entry.abbrev().isEmpty() ? full : entry.abbrev().toLowerCase(Locale.ROOT);
            result.add(needle.length() > abbrev.length() ? full : abbrev);
        }
        return result;
    }

    /** {@code 1..totalPages} for {@code /ap git history [page]}. */
    private List<String> suggestHistoryPages(String typed) {
        GitHistory history = plugin.getGitHistory();
        if (history == null || !history.isLoaded() || history.getEntries().isEmpty()) {
            return Collections.emptyList();
        }
        int totalPages = AnarchyPhantomsPlugin.historyPageCount(history.getEntries().size());
        List<String> pages = new ArrayList<>(totalPages);
        for (int page = 1; page <= totalPages; page++) {
            pages.add(Integer.toString(page));
        }
        return matchPrefix(pages, typed);
    }

    /** Case-insensitive prefix filter, preserving the candidates' order. */
    private static List<String> matchPrefix(List<String> candidates, String typed) {
        String needle = typed.toLowerCase(Locale.ROOT);
        List<String> result = new ArrayList<>();
        for (String candidate : candidates) {
            if (candidate.toLowerCase(Locale.ROOT).startsWith(needle)) {
                result.add(candidate);
            }
        }
        return result;
    }
}
