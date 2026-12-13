package com.anarchyphantoms.phantomcontrol;

import org.bukkit.Material;
import org.bukkit.configuration.file.FileConfiguration;

import java.util.EnumSet;
import java.util.List;
import java.util.Set;
import java.util.logging.Logger;

/**
 * Typed accessor over config.yml values, re-read on demand so /anarchyphantoms reload works.
 */
public final class PluginSettings {

    /** config.yml key for {@link #isPlanErrorLoggingEnabled()}; also written by /ap errorlog. */
    static final String PLAN_LOG_ERRORS_PATH = "plan-integration.log-errors";

    private final AnarchyPhantomsPlugin plugin;

    private boolean blockOverworldSpawns;
    private boolean onlySpawnInEnd;
    private Set<Material> allowedSurfaceBlocks;
    private int surfaceCheckDepth;
    private boolean passiveUntilAttacked;
    private boolean silenceScreechUntilAttacked;
    private long provokedDurationTicks;
    private double provokedDamageMultiplier;
    private boolean relentlessReengagement;
    private boolean endSpawningEnabled;
    private double endSpawnChance;
    private double spawnCheckRadius;
    private int maxPhantomsPerPlayer;
    private boolean debugEnabled;
    private boolean planIntegrationEnabled;
    private int planEventRetentionDays;
    private volatile boolean planErrorLoggingEnabled;

    // Runtime-only override for debug mode, set via /ap debug [on|off].
    // Null means "no runtime override, fall back to config.yml's value."
    // Kept separate from the config-derived field so that /ap reload
    // re-reading config.yml doesn't silently clobber a debug toggle an
    // admin just set live from in-game/console.
    private Boolean debugRuntimeOverride;

    public PluginSettings(AnarchyPhantomsPlugin plugin) {
        this.plugin = plugin;
        reload();
    }

    public void reload() {
        FileConfiguration config = plugin.getConfig();
        Logger logger = plugin.getLogger();

        this.blockOverworldSpawns = config.getBoolean("phantoms.block-overworld-spawns", true);
        this.onlySpawnInEnd = config.getBoolean("phantoms.only-spawn-in-end", true);
        // Clamped to at least PhantomEndSpawner.MAX_HEIGHT_ABOVE_GROUND: if
        // this were shallower than the height End spawns are actually
        // placed at, PhantomSpawnListener's downward veto scan would never
        // reach the real surface and would cancel every End-spawned
        // phantom regardless of end-spawning config (see MAX_HEIGHT_ABOVE_GROUND
        // javadoc). A misconfigured/stale config.yml can no longer
        // reintroduce that bug.
        int configuredDepth = config.getInt("phantoms.surface-check-depth", PhantomEndSpawner.MAX_HEIGHT_ABOVE_GROUND + 5);
        this.surfaceCheckDepth = Math.max(PhantomEndSpawner.MAX_HEIGHT_ABOVE_GROUND, configuredDepth);
        if (configuredDepth < PhantomEndSpawner.MAX_HEIGHT_ABOVE_GROUND) {
            logger.warning("[AnarchyPhantoms] phantoms.surface-check-depth (" + configuredDepth
                    + ") is lower than end-spawning's max height-above-ground ("
                    + PhantomEndSpawner.MAX_HEIGHT_ABOVE_GROUND + "); clamping to "
                    + surfaceCheckDepth + " so End-spawned phantoms aren't silently vetoed.");
        }
        this.passiveUntilAttacked = config.getBoolean("phantoms.passive-until-attacked", true);
        this.silenceScreechUntilAttacked = config.getBoolean("phantoms.silence-screech-until-attacked", true);
        this.provokedDurationTicks = config.getLong("phantoms.provoked-duration-ticks", 6000);
        // Clamped to a sane floor: 0 or negative would make provoked phantoms
        // deal no damage (or heal on hit, for negative), which is never
        // what a misconfigured value actually means here.
        this.provokedDamageMultiplier = Math.max(0.1, config.getDouble("phantoms.provoked-damage-multiplier", 3.0));
        this.relentlessReengagement = config.getBoolean("phantoms.relentless-reengagement", true);
        this.endSpawningEnabled = config.getBoolean("phantoms.end-spawning.enabled", true);
        this.endSpawnChance = clamp01(config.getDouble("phantoms.end-spawning.spawn-chance", 0.15));
        this.spawnCheckRadius = Math.max(1.0, config.getDouble("phantoms.end-spawning.spawn-check-radius", 32.0));
        this.maxPhantomsPerPlayer = Math.max(0, config.getInt("phantoms.end-spawning.max-phantoms-per-player", 4));
        this.debugEnabled = config.getBoolean("debug.enabled", false);
        this.planIntegrationEnabled = config.getBoolean("plan-integration.enabled", true);
        // 0 (or less) keeps the event log forever; lifetime totals are kept either way.
        this.planEventRetentionDays = Math.max(0, config.getInt("plan-integration.event-retention-days", 30));
        this.planErrorLoggingEnabled = config.getBoolean(PLAN_LOG_ERRORS_PATH, true);

        List<String> materialNames = config.getStringList("phantoms.allowed-surface-blocks");
        EnumSet<Material> materials = EnumSet.noneOf(Material.class);
        if (materialNames.isEmpty()) {
            materials.add(Material.END_STONE);
            materials.add(Material.CHORUS_PLANT);
            materials.add(Material.CHORUS_FLOWER);
        } else {
            for (String name : materialNames) {
                Material material = Material.matchMaterial(name);
                if (material != null) {
                    materials.add(material);
                } else {
                    logger.warning("[AnarchyPhantoms] Unknown material in allowed-surface-blocks: " + name);
                }
            }
        }
        this.allowedSurfaceBlocks = materials;
    }

    public boolean isBlockOverworldSpawns() {
        return blockOverworldSpawns;
    }

    public boolean isOnlySpawnInEnd() {
        return onlySpawnInEnd;
    }

    public Set<Material> getAllowedSurfaceBlocks() {
        return allowedSurfaceBlocks;
    }

    public int getSurfaceCheckDepth() {
        return surfaceCheckDepth;
    }

    public boolean isPassiveUntilAttacked() {
        return passiveUntilAttacked;
    }

    public boolean isSilenceScreechUntilAttacked() {
        return silenceScreechUntilAttacked;
    }

    public long getProvokedDurationTicks() {
        return provokedDurationTicks;
    }

    public double getProvokedDamageMultiplier() {
        return provokedDamageMultiplier;
    }

    public boolean isRelentlessReengagement() {
        return relentlessReengagement;
    }

    public boolean isEndSpawningEnabled() {
        return endSpawningEnabled;
    }

    public double getEndSpawnChance() {
        return endSpawnChance;
    }

    public double getSpawnCheckRadius() {
        return spawnCheckRadius;
    }

    public int getMaxPhantomsPerPlayer() {
        return maxPhantomsPerPlayer;
    }

    /** Whether to log to Plan Player Analytics when it's installed. Read at startup only. */
    public boolean isPlanIntegrationEnabled() {
        return planIntegrationEnabled;
    }

    /** Days of detailed phantom events to keep in Plan's database; 0 keeps them forever. */
    public int getPlanEventRetentionDays() {
        return planEventRetentionDays;
    }

    /**
     * Whether the plugin's own warnings and errors are logged to Plan as events
     * (see {@link PluginErrorLogHandler}). On by default. Read on every logged
     * warning, from any thread, so it's volatile.
     */
    public boolean isPlanErrorLoggingEnabled() {
        return planErrorLoggingEnabled;
    }

    /**
     * Applies a {@code /ap errorlog} toggle immediately. The command also
     * writes it to config.yml, so it lasts across reloads and restarts.
     */
    public void setPlanErrorLoggingEnabled(boolean enabled) {
        this.planErrorLoggingEnabled = enabled;
    }

    /**
     * Whether debug logging is currently active: a runtime toggle (from
     * /ap debug) takes precedence if set, otherwise falls back to
     * config.yml's debug.enabled value.
     */
    public boolean isDebugEnabled() {
        return debugRuntimeOverride != null ? debugRuntimeOverride : debugEnabled;
    }

    /**
     * Sets a runtime override for debug mode, independent of config.yml.
     * Persists until the server restarts or is explicitly cleared; survives
     * /ap reload since reload() never touches debugRuntimeOverride.
     */
    public void setDebugRuntimeOverride(boolean enabled) {
        this.debugRuntimeOverride = enabled;
    }

    private static double clamp01(double value) {
        return Math.max(0.0, Math.min(1.0, value));
    }
}