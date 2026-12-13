package com.anarchyphantoms.phantomcontrol;

import java.io.File;
import java.io.IOException;
import java.util.List;
import java.util.Optional;
import java.util.logging.Level;
import net.kyori.adventure.text.Component;
import net.kyori.adventure.text.event.ClickEvent;
import net.kyori.adventure.text.event.HoverEvent;
import net.kyori.adventure.text.format.NamedTextColor;
import net.kyori.adventure.text.format.TextDecoration;
import org.bukkit.command.Command;
import org.bukkit.command.CommandSender;
import org.bukkit.command.PluginCommand;
import org.bukkit.configuration.InvalidConfigurationException;
import org.bukkit.configuration.file.YamlConfiguration;
import org.bukkit.entity.Player;
import org.bukkit.plugin.java.JavaPlugin;

/**
 * AnarchyPhantoms - Phantom Control
 *
 * Restricts Phantom spawning to The End dimension only, and only directly
 * above end stone or chorus plant/chorus flower blocks. Phantoms remain
 * passive (non-targeting, silent) until a player actually attacks one,
 * at which point that specific phantom becomes hostile and vocal.
 */
public class AnarchyPhantomsPlugin extends JavaPlugin {

    private PluginSettings settings;
    private PhantomProvocationTracker provocationTracker;
    private PhantomDebugNotifier debugNotifier;
    private PhantomSpawnCauseTag spawnCauseTag;
    private PhantomStatsTracker statsTracker;
    private BuildInfo buildInfo;
    private GitHistory gitHistory;
    private PluginUpdater pluginUpdater;
    /** Non-null only while the Plan integration is running. Typed as PlanHook, which is only loaded if Plan is installed. */
    private PlanHook planHook;
    /** Records this plugin's warnings/errors as events; attached from onEnable to onDisable. */
    private PluginErrorLogHandler errorLogHandler;

    @Override
    public void onEnable() {
        // First, so warnings from the rest of startup (config, build info)
        // are captured too. It holds them until start() below; the settings
        // check is deferred until then because settings don't exist yet.
        this.errorLogHandler = new PluginErrorLogHandler(
                () -> settings == null || settings.isPlanErrorLoggingEnabled());
        errorLogHandler.install(getLogger());

        saveDefaultConfig();

        // buildInfo comes first: the startup banner shows the build's commit,
        // and statsTracker stamps every event it dispatches with that hash
        // (see PhantomEvent/PhantomStatsTracker), so it needs a reference to
        // it at construction time.
        this.buildInfo = new BuildInfo(this);
        printStartupBanner();

        this.settings = new PluginSettings(this);
        this.provocationTracker = new PhantomProvocationTracker(this);
        this.debugNotifier = new PhantomDebugNotifier(this);
        this.spawnCauseTag = new PhantomSpawnCauseTag(this);
        this.statsTracker = new PhantomStatsTracker(buildInfo);
        this.gitHistory = new GitHistory(this);
        this.pluginUpdater = new PluginUpdater(this);

        PluginCommand rootCommand = getCommand("anarchyphantoms");
        if (rootCommand != null) {
            rootCommand.setTabCompleter(new AnarchyPhantomsTabCompleter(this));
        }

        PhantomSpawnListener spawnListener = new PhantomSpawnListener(this);
        PhantomBehaviorListener behaviorListener = new PhantomBehaviorListener(this, provocationTracker);
        PhantomSoundListener soundListener = new PhantomSoundListener(this, provocationTracker);
        PhantomEndSpawner endSpawner = new PhantomEndSpawner(this);

        getServer().getPluginManager().registerEvents(spawnListener, this);
        getServer().getPluginManager().registerEvents(behaviorListener, this);
        getServer().getPluginManager().registerEvents(soundListener, this);
        getServer().getPluginManager().registerEvents(endSpawner, this);

        // PlayerJoinEvent only fires for players connecting after this point,
        // so anyone already online (e.g. this plugin was loaded via a
        // server-wide /reload rather than a fresh boot) needs their spawn
        // task started explicitly here too.
        for (Player player : getServer().getOnlinePlayers()) {
            endSpawner.startTaskForExisting(player);
        }

        startPlanIntegration();
        // After the Plan hook (if any) has connected the tracker to storage,
        // so buffered startup warnings have somewhere to go.
        errorLogHandler.start(statsTracker);

        getLogger().info("AnarchyPhantoms phantom control enabled: End-only spawns, endstone/chorus surface required, passive until attacked.");
    }

    @Override
    public void onDisable() {
        if (planHook != null) {
            planHook.shutdown();
            planHook = null;
        }
        if (errorLogHandler != null) {
            // Loggers can outlive this plugin instance (/reload, Plugman), so
            // never leave our handler attached to them.
            errorLogHandler.uninstall();
            errorLogHandler = null;
        }
        getLogger().info("AnarchyPhantoms phantom control disabled.");
    }

    /**
     * The phantom splash in the console (see {@link StartupBanner}), printed
     * first so it heads this plugin's own startup lines. Off with
     * {@code startup-banner: false}. Purely cosmetic, so a failure here is
     * logged and enabling carries on.
     */
    private void printStartupBanner() {
        if (!getConfig().getBoolean("startup-banner", true)) {
            return;
        }
        try {
            for (Component line : StartupBanner.lines(getPluginMeta().getVersion(), buildInfo)) {
                getComponentLogger().info(line);
            }
        } catch (RuntimeException | LinkageError bannerProblem) {
            getLogger().log(Level.WARNING, "Could not print the startup banner (cosmetic only).", bannerProblem);
        }
    }

    /**
     * Plan is an optional soft-dependency (see plugin.yml). PlanHook is only
     * ever loaded once the Plan plugin is known to be present, so servers
     * without Plan never load a class that references Plan's API. The catch
     * is a last line of defence (e.g. a Plan build too old to have the API
     * classes at all): Plan problems must never stop this plugin enabling.
     */
    private void startPlanIntegration() {
        if (getServer().getPluginManager().getPlugin("Plan") == null) {
            getLogger().info("Plan Player Analytics not found - skipping Plan integration (this is optional and not an error).");
            return;
        }
        if (!settings.isPlanIntegrationEnabled()) {
            getLogger().info("Plan integration is turned off in config.yml (plan-integration.enabled).");
            return;
        }
        try {
            PlanHook hook = new PlanHook(this, statsTracker);
            if (hook.enable()) {
                planHook = hook;
            }
        } catch (LinkageError | RuntimeException planProblem) {
            getLogger().log(Level.WARNING,
                    "Could not start the Plan Player Analytics integration; AnarchyPhantoms works normally without it.", planProblem);
        }
    }

    @Override
    public boolean onCommand(CommandSender sender, Command command, String label, String[] args) {
        if (command.getName().equalsIgnoreCase("anarchyphantoms")) {
            // Every subcommand is operator-only. Gate here, once, at the top,
            // so nothing added later can accidentally slip through unguarded.
            if (!sender.hasPermission("anarchyphantoms.admin")) {
                sender.sendMessage("You do not have permission to do that.");
                return true;
            }

            if (args.length == 0 || args[0].equalsIgnoreCase("help")) {
                sendHelp(sender, label);
                return true;
            }
            if (args[0].equalsIgnoreCase("ver") || args[0].equalsIgnoreCase("version")) {
                sendVersion(sender);
                return true;
            }
            if (args.length > 0 && args[0].equalsIgnoreCase("git")) {
                handleGitCommand(sender, args);
                return true;
            }
            if (args[0].equalsIgnoreCase("plan")) {
                sendPlanStatus(sender);
                return true;
            }
            if (args.length > 0 && args[0].equalsIgnoreCase("reload")) {
                reloadConfig();
                settings.reload();
                sender.sendMessage("[AnarchyPhantoms] Configuration reloaded.");
                return true;
            }
            if (args.length > 0 && args[0].equalsIgnoreCase("update")) {
                pluginUpdater.update(sender);
                return true;
            }
            if (args.length > 0 && args[0].equalsIgnoreCase("rollback")) {
                if (args.length < 2) {
                    sender.sendMessage("[AnarchyPhantoms] Usage: /anarchyphantoms rollback <hash>");
                    return true;
                }
                pluginUpdater.rollback(sender, args[1]);
                return true;
            }
            if (args.length > 0 && args[0].equalsIgnoreCase("debug")) {
                if (args.length < 2) {
                    sender.sendMessage("[AnarchyPhantoms] Debug logging is currently "
                            + (settings.isDebugEnabled() ? "ON" : "OFF") + ".");
                    sender.sendMessage("[AnarchyPhantoms] Usage: /anarchyphantoms debug <on|off>");
                    return true;
                }
                String state = args[1];
                if (state.equalsIgnoreCase("on")) {
                    settings.setDebugRuntimeOverride(true);
                    sender.sendMessage("[AnarchyPhantoms] Debug logging enabled.");
                } else if (state.equalsIgnoreCase("off")) {
                    settings.setDebugRuntimeOverride(false);
                    sender.sendMessage("[AnarchyPhantoms] Debug logging disabled.");
                } else {
                    sender.sendMessage("[AnarchyPhantoms] Usage: /anarchyphantoms debug <on|off>");
                }
                return true;
            }
            if (args[0].equalsIgnoreCase("errorlog")) {
                handleErrorLogCommand(sender, args);
                return true;
            }
            sender.sendMessage("[AnarchyPhantoms] Unknown subcommand '" + args[0] + "'. Run /" + label + " help for a list of commands.");
            return true;
        }
        return false;
    }

    /** "/ap" or "/ap help" - lists all subcommands. Only reachable by admins (see onCommand). */
    private void sendHelp(CommandSender sender, String label) {
        sender.sendMessage("[AnarchyPhantoms] Commands:");
        sender.sendMessage("  /" + label + " help - Shows this list.");
        sender.sendMessage("  /" + label + " ver - Shows the running build's version/commit info.");
        sender.sendMessage("  /" + label + " git - Shows the current build's commit, with full message.");
        sender.sendMessage("  /" + label + " git info <hash> - Shows full detail for a specific baked-in commit.");
        sender.sendMessage("  /" + label + " git history [page] - Lists baked-in commit history, newest first.");
        sender.sendMessage("  /" + label + " plan - Shows whether phantom stats are being logged to Plan Player Analytics.");
        sender.sendMessage("  /" + label + " reload - Reloads config.yml without a restart.");
        sender.sendMessage("  /" + label + " debug <on|off> - Toggles debug logging at runtime.");
        sender.sendMessage("  /" + label + " errorlog <on|off> - Turns logging this plugin's warnings/errors to Plan on or off (saved to config.yml).");
        sender.sendMessage("  /" + label + " update - Stages the latest CI-validated build. Requires a restart to apply.");
        sender.sendMessage("  /" + label + " rollback <hash> - Stages a specific past CI-validated build. Requires a restart to apply.");
        if (sender.hasPermission(PhantomDebugNotifier.DEBUG_VIEW_PERMISSION)) {
            sender.sendMessage("[AnarchyPhantoms] You have '" + PhantomDebugNotifier.DEBUG_VIEW_PERMISSION
                    + "' - debug lines (spawns, aggro changes) will show in your chat while debug mode is on.");
        }
    }

    /**
     * "/ap plan" - status of the Plan integration. The status includes a
     * COUNT query, so it's gathered on an async thread rather than stalling
     * the main thread on Plan's database.
     */
    private void sendPlanStatus(CommandSender sender) {
        PlanHook hook = planHook;
        if (hook == null) {
            String reason = getServer().getPluginManager().getPlugin("Plan") == null
                    ? "Plan Player Analytics isn't installed."
                    : !settings.isPlanIntegrationEnabled()
                    ? "It's turned off in config.yml (plan-integration.enabled)."
                    : "It couldn't start; see the server log from startup.";
            sender.sendMessage("[AnarchyPhantoms] Plan integration is not running. " + reason);
            return;
        }
        getServer().getAsyncScheduler().runNow(this, task -> {
            List<String> lines = hook.statusLines();
            sender.sendMessage("[AnarchyPhantoms] Plan integration:");
            for (String line : lines) {
                sender.sendMessage("  " + line);
            }
            sender.sendMessage("  " + errorLogStatus());
        });
    }

    /**
     * "/ap errorlog [on|off]". Unlike /ap debug (a temporary runtime
     * override), this is a setting: the new value is written to config.yml,
     * so it survives /ap reload and restarts.
     */
    private void handleErrorLogCommand(CommandSender sender, String[] args) {
        if (args.length < 2) {
            sender.sendMessage("[AnarchyPhantoms] " + errorLogStatus());
            if (planHook == null) {
                sender.sendMessage("[AnarchyPhantoms] (The Plan integration isn't running, so nothing is being stored either way. See /ap plan.)");
            }
            sender.sendMessage("[AnarchyPhantoms] Usage: /anarchyphantoms errorlog <on|off>");
            return;
        }
        boolean enable;
        if (args[1].equalsIgnoreCase("on")) {
            enable = true;
        } else if (args[1].equalsIgnoreCase("off")) {
            enable = false;
        } else {
            sender.sendMessage("[AnarchyPhantoms] Usage: /anarchyphantoms errorlog <on|off>");
            return;
        }
        String what = "Logging AnarchyPhantoms warnings and errors to Plan";
        if (settings.isPlanErrorLoggingEnabled() == enable) {
            sender.sendMessage("[AnarchyPhantoms] " + what + " is already " + (enable ? "on" : "off") + ".");
            return;
        }

        settings.setPlanErrorLoggingEnabled(enable);
        getConfig().set(PluginSettings.PLAN_LOG_ERRORS_PATH, enable);
        boolean saved = saveConfigValue(PluginSettings.PLAN_LOG_ERRORS_PATH, enable, List.of(
                "Also log AnarchyPhantoms' own warnings and errors to Plan (they show",
                "in the panel's Plugin Errors table). Toggle with /ap errorlog <on|off>."));
        sender.sendMessage("[AnarchyPhantoms] " + what + " is now " + (enable ? "ON" : "OFF") + "."
                + (saved ? " Saved to config.yml."
                        : " Could not save config.yml (see console), so this lasts until the next restart or /ap reload."));
    }

    /** One status line, shared by /ap errorlog and /ap plan. */
    private String errorLogStatus() {
        StringBuilder line = new StringBuilder("Error logging (warnings/errors to Plan): ")
                .append(settings.isPlanErrorLoggingEnabled() ? "ON" : "OFF");
        PluginErrorLogHandler handler = errorLogHandler;
        if (handler != null) {
            line.append(" - ").append(handler.recordedCount()).append(" recorded this session");
            if (handler.suppressedCount() > 0) {
                line.append(", ").append(handler.suppressedCount()).append(" skipped (over ")
                        .append(PluginErrorLogHandler.MAX_EVENTS_PER_MINUTE).append("/minute)");
            }
        }
        return line.toString();
    }

    /**
     * Writes one value into config.yml on disk without applying anything
     * else from it: the file is re-read first, so hand edits that haven't been
     * /ap reload-ed yet are kept as they are, not overwritten with the
     * in-memory copy. If the file can't be parsed it's left untouched.
     *
     * @param commentsIfNew comment lines to put above the key if the file didn't have it yet
     *                      (a config.yml from before the key existed)
     */
    private boolean saveConfigValue(String path, Object value, List<String> commentsIfNew) {
        File file = new File(getDataFolder(), "config.yml");
        YamlConfiguration onDisk = new YamlConfiguration();
        try {
            if (file.exists()) {
                onDisk.load(file);
            }
            boolean isNew = !onDisk.contains(path, true);
            onDisk.set(path, value);
            if (isNew) {
                onDisk.setComments(path, commentsIfNew);
            }
            onDisk.save(file);
            return true;
        } catch (IOException | InvalidConfigurationException | RuntimeException failure) {
            getLogger().log(Level.WARNING, "Could not save " + path + " to config.yml", failure);
            return false;
        }
    }

    /**
     * "/ap ver" - the plain-text build summary (commit/branch/build time),
     * followed by a clickable, hoverable link to the plugin's source
     * repository. The link is sent as its own Adventure component (rather
     * than folded into the summary line) so every {@link CommandSender} -
     * players and console alike - gets a properly clickable entry, with a
     * plain fallback for anything console-side that doesn't render click
     * events.
     */
    private void sendVersion(CommandSender sender) {
        sender.sendMessage("[AnarchyPhantoms] " + buildInfo.summary());

        Component repoLine = Component.text("Source: ", NamedTextColor.GRAY)
                .append(Component.text(BuildInfo.REPO_URL, NamedTextColor.AQUA)
                        .decorate(TextDecoration.UNDERLINED)
                        .clickEvent(ClickEvent.openUrl(BuildInfo.REPO_URL))
                        .hoverEvent(HoverEvent.showText(
                                Component.text("Click to open the repository", NamedTextColor.GRAY))));
        sender.sendMessage(repoLine);
    }

    /**
     * Handles "/ap git", "/ap git info <hash>", and "/ap git history [page]".
     * Split out of {@link #onCommand} to keep that method's top-level
     * dispatch readable now that the git subtree has its own arg parsing.
     */
    private void handleGitCommand(CommandSender sender, String[] args) {
        // args[0] is "git" itself; args[1] (if present) is the git subcommand.
        String sub = args.length > 1 ? args[1] : null;

        if (sub == null) {
            sendGitCurrentCommit(sender);
            return;
        }

        if (sub.equalsIgnoreCase("info")) {
            if (args.length < 3) {
                sender.sendMessage("[AnarchyPhantoms] Usage: /anarchyphantoms git info <hash>");
                return;
            }
            sendGitInfo(sender, args[2]);
            return;
        }

        if (sub.equalsIgnoreCase("history")) {
            int page = 1;
            if (args.length >= 3) {
                try {
                    page = Integer.parseInt(args[2]);
                } catch (NumberFormatException e) {
                    sender.sendMessage("[AnarchyPhantoms] Usage: /anarchyphantoms git history [page]");
                    return;
                }
            }
            sendGitHistory(sender, page);
            return;
        }

        sender.sendMessage("[AnarchyPhantoms] Usage: /anarchyphantoms git [info <hash>|history [page]]");
    }

    /** "/ap git" - current build's commit, expanded with the full commit message. */
    private void sendGitCurrentCommit(CommandSender sender) {
        sender.sendMessage("[AnarchyPhantoms] " + buildInfo.summary());

        if (!buildInfo.isLoaded()) {
            return;
        }

        // The current build's own commit may or may not be in the baked-in
        // history list (e.g. history export failed, or ran with a shallow
        // clone while git-commit-id still found the HEAD commit fine via
        // its own separate lookup) - fall back gracefully if it's absent.
        Optional<GitHistory.CommitEntry> current = gitHistory.findByHash(buildInfo.getCommitFull());
        if (current.isEmpty()) {
            sender.sendMessage("[AnarchyPhantoms] (Full commit message unavailable - not in baked-in history.)");
            return;
        }

        sendCommitDetail(sender, current.get());
    }

    /** "/ap git info <hash>" - full detail for one specific baked-in commit. */
    private void sendGitInfo(CommandSender sender, String hashQuery) {
        if (!gitHistory.isLoaded() || gitHistory.getEntries().isEmpty()) {
            sender.sendMessage("[AnarchyPhantoms] No commit history is embedded in this build.");
            return;
        }

        Optional<GitHistory.CommitEntry> entry = gitHistory.findByHash(hashQuery);
        if (entry.isEmpty()) {
            sender.sendMessage("[AnarchyPhantoms] No commit matching '" + hashQuery
                    + "' found in the last " + gitHistory.getEntries().size() + " baked-in commits "
                    + "(either it doesn't exist, or the prefix is ambiguous).");
            return;
        }

        sendCommitDetail(sender, entry.get());
    }

    private static final int HISTORY_PAGE_SIZE = 8;

    /** Pages "/ap git history" splits {@code entryCount} commits into (at least 1). */
    static int historyPageCount(int entryCount) {
        return Math.max(1, (entryCount + HISTORY_PAGE_SIZE - 1) / HISTORY_PAGE_SIZE);
    }

    /** "/ap git history [page]" - paginated list of baked-in commits, newest first. */
    private void sendGitHistory(CommandSender sender, int page) {
        List<GitHistory.CommitEntry> entries = gitHistory.getEntries();

        if (!gitHistory.isLoaded() || entries.isEmpty()) {
            sender.sendMessage("[AnarchyPhantoms] No commit history is embedded in this build.");
            return;
        }

        int totalPages = historyPageCount(entries.size());
        if (page < 1 || page > totalPages) {
            sender.sendMessage("[AnarchyPhantoms] Invalid page " + page + " (valid range: 1-" + totalPages + ").");
            return;
        }

        int fromIndex = (page - 1) * HISTORY_PAGE_SIZE;
        int toIndex = Math.min(fromIndex + HISTORY_PAGE_SIZE, entries.size());

        sender.sendMessage("[AnarchyPhantoms] Commit history (page " + page + "/" + totalPages + "):");
        for (GitHistory.CommitEntry entry : entries.subList(fromIndex, toIndex)) {
            sender.sendMessage("  " + entry.abbrev() + " - " + entry.subject() + " (" + entry.formattedTime() + ")");
        }
        if (page < totalPages) {
            sender.sendMessage("[AnarchyPhantoms] Use /anarchyphantoms git history " + (page + 1) + " for more.");
        }
    }

    /** Shared full-detail rendering used by both "/ap git" and "/ap git info <hash>". */
    private void sendCommitDetail(CommandSender sender, GitHistory.CommitEntry entry) {
        sender.sendMessage("[AnarchyPhantoms] " + entry.abbrev() + " (" + entry.hash() + ")");
        sender.sendMessage("  Date: " + entry.formattedTime());
        sender.sendMessage("  Subject: " + entry.subject());
        if (entry.hasBody()) {
            sender.sendMessage("  Description:");
            for (String line : entry.body().split("\n", -1)) {
                sender.sendMessage("    " + line);
            }
        }
    }

    public PluginSettings getSettings() {
        return settings;
    }

    public PhantomProvocationTracker getProvocationTracker() {
        return provocationTracker;
    }

    public PhantomDebugNotifier getDebugNotifier() {
        return debugNotifier;
    }

    public PhantomSpawnCauseTag getSpawnCauseTag() {
        return spawnCauseTag;
    }

    public PhantomStatsTracker getStatsTracker() {
        return statsTracker;
    }

    public BuildInfo getBuildInfo() {
        return buildInfo;
    }

    public GitHistory getGitHistory() {
        return gitHistory;
    }
}