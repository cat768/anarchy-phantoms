package com.anarchyphantoms.phantomcontrol;

import java.util.UUID;

/**
 * One immutable phantom-activity event: the unit that gets logged to Plan's
 * database (see {@link PlanStatsRepository}) and shown in the Plan panel's
 * recent-activity tables.
 *
 * <p>Captures what {@link PhantomDebugNotifier} would otherwise print and
 * discard: where it happened, the surface below it, a cause label, the chance
 * roll that gated it, and the git commit of the build that logged it, so any
 * row can be traced back to the exact plugin version that produced it.
 *
 * <p>Plan-free on purpose: this class is loaded whether or not Plan is
 * installed.
 *
 * @param type            what kind of event this is.
 * @param playerId        the player this event belongs to, or null if no
 *                        single player is responsible (a vetoed spawn).
 * @param playerName      that player's name when the event was recorded, or
 *                        null if unknown (e.g. they were offline).
 * @param atMillis        wall-clock time of the event (epoch millis).
 * @param worldName       world name, or null if not applicable.
 * @param x               block X, or null if not applicable.
 * @param y               block Y, or null if not applicable.
 * @param z               block Z, or null if not applicable.
 * @param surfaceMaterial surface block below a spawn (e.g. "END_STONE"), or null.
 * @param causeLabel      human-readable cause, e.g. "attacked by player Notch",
 *                        the logged message for a plugin warning/error, or null.
 * @param rollValue       the chance roll that let this event happen, or null.
 * @param gitCommitAbbrev short commit hash of the logging build, or "unknown".
 * @param gitDirty        whether that build had uncommitted changes.
 */
record PhantomEvent(
        Type type,
        UUID playerId,
        String playerName,
        long atMillis,
        String worldName,
        Integer x,
        Integer y,
        Integer z,
        String surfaceMaterial,
        String causeLabel,
        Double rollValue,
        String gitCommitAbbrev,
        boolean gitDirty
) {

    /** Every kind of event this plugin logs. Stored by name, so never rename a constant. */
    enum Type {
        /** The End-spawner spawned a phantom near a player, and it survived the spawn checks. */
        SPAWN_SUCCESS,
        /** The End-spawner's world.spawn() was cancelled (surface/dimension check, or another plugin). */
        SPAWN_VETOED,
        /** The End-spawner found no allowed surface block in any column it sampled, so it never tried to spawn. */
        LOCATION_PICK_MISS,
        /** A player provoked a passive phantom by hitting it. */
        PROVOCATION,
        /** A provoked phantom's provocation window ran out and it went passive again. */
        PROVOCATION_EXPIRED,
        /**
         * AnarchyPhantoms logged a WARNING (see {@link PluginErrorLogHandler}).
         * The message is in {@code causeLabel}; there's no player or location.
         */
        PLUGIN_WARNING,
        /** AnarchyPhantoms logged a SEVERE error. Same shape as {@link #PLUGIN_WARNING}. */
        PLUGIN_ERROR;

        /** Whether this is a logged plugin problem rather than phantom activity. */
        boolean isPluginProblem() {
            return this == PLUGIN_WARNING || this == PLUGIN_ERROR;
        }
    }

    static Builder builder(Type type) {
        return new Builder(type);
    }

    /** Keeps call sites readable instead of thirteen positional constructor arguments. */
    static final class Builder {
        private final Type type;
        private UUID playerId;
        private String playerName;
        private long atMillis = System.currentTimeMillis();
        private String worldName;
        private Integer x;
        private Integer y;
        private Integer z;
        private String surfaceMaterial;
        private String causeLabel;
        private Double rollValue;

        private Builder(Type type) {
            this.type = type;
        }

        Builder player(UUID playerId, String playerName) {
            this.playerId = playerId;
            this.playerName = playerName;
            return this;
        }

        Builder atMillis(long atMillis) {
            this.atMillis = atMillis;
            return this;
        }

        Builder location(String worldName, int x, int y, int z) {
            this.worldName = worldName;
            this.x = x;
            this.y = y;
            this.z = z;
            return this;
        }

        Builder surface(String surfaceMaterial) {
            this.surfaceMaterial = surfaceMaterial;
            return this;
        }

        Builder cause(String causeLabel) {
            this.causeLabel = causeLabel;
            return this;
        }

        Builder roll(double rollValue) {
            this.rollValue = rollValue;
            return this;
        }

        /** Stamps the running build's commit (see BuildInfo) onto the finished event. */
        PhantomEvent build(BuildInfo buildInfo) {
            return build(buildInfo.getCommitAbbrev(), buildInfo.isDirty());
        }

        PhantomEvent build(String gitCommitAbbrev, boolean gitDirty) {
            return new PhantomEvent(
                    type, playerId, playerName, atMillis, worldName, x, y, z,
                    surfaceMaterial, causeLabel, rollValue,
                    gitCommitAbbrev, gitDirty
            );
        }
    }
}
