package com.anarchyphantoms.phantomcontrol;

import java.util.UUID;

/**
 * A single, immutable phantom-activity event - the atomic unit of the new
 * event-log persistence model (see {@link PlanStatsRepository}).
 *
 * This intentionally captures everything {@link PhantomDebugNotifier} would
 * otherwise only ever print to console/chat and then discard: exact
 * location, the surface it spawned above, the cause/attribution label, and
 * (for chance-gated events) the actual roll value against the configured
 * threshold. Nothing here is derived or aggregated - aggregation happens by
 * querying many of these, not by pre-summarizing at write time - so the
 * event log stays the single source of truth and every counter/table shown
 * in Plan is reproducible from it.
 *
 * {@code gitCommitAbbrev}/{@code gitDirty} are stamped onto every single
 * event (not just once per session) at the request of the plugin author, so
 * any individual logged row can be traced back to exactly which build of
 * the plugin produced it, even if the server was restarted onto a different
 * build partway through a session.
 *
 * @param type            what kind of event this is.
 * @param playerId         the player this event is attributed to, or null
 *                          for events with no single attributable player -
 *                          e.g. a vetoed spawn from a vanilla/natural
 *                          CreatureSpawnEvent routed through
 *                          PhantomSpawnListener alone, which has no player
 *                          in scope at all (unlike PhantomEndSpawner's own
 *                          active spawns, which always know the player).
 * @param atMillis          wall-clock time of the event (epoch millis).
 * @param worldName         name of the world the event happened in, or null
 *                           if not applicable/unknown.
 * @param x                 block X, or null if not applicable.
 * @param y                 block Y, or null if not applicable.
 * @param z                 block Z, or null if not applicable.
 * @param surfaceMaterial   the surface material found below the event
 *                          location (e.g. "END_STONE"), or null if not
 *                          applicable/not found.
 * @param causeLabel        human-readable cause/attribution, e.g.
 *                          "End-spawner near player Notch" or
 *                          "attacked by player Notch". Null if not
 *                          applicable.
 * @param rollValue         the random roll that gated this event against its
 *                          configured chance threshold (e.g. the End-spawn
 *                          chance roll), or null for events with no
 *                          associated roll.
 * @param gitCommitAbbrev   short (7-char) commit hash of the plugin build
 *                          that produced this event, or "unknown" if build
 *                          metadata wasn't available (see BuildInfo).
 * @param gitDirty          whether the build that produced this event had
 *                          uncommitted changes in its working tree.
 */
record PhantomEvent(
        Type type,
        UUID playerId,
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

    /**
     * Every kind of event this plugin can log. Deliberately mirrors the
     * distinct call sites already present in PhantomStatsTracker/
     * PhantomDebugNotifier, rather than introducing new distinctions that
     * don't correspond to anything the plugin's logic already tracks.
     */
    enum Type {
        /** A phantom was actively spawned near a player by PhantomEndSpawner and survived PhantomSpawnListener's veto check. */
        SPAWN_SUCCESS,
        /** PhantomEndSpawner's world.spawn() call was vetoed after the fact (surface/dimension checks, or another plugin). */
        SPAWN_VETOED,
        /** PhantomEndSpawner's pickSpawnLocation exhausted every sampled column with no allowed surface block found. */
        LOCATION_PICK_MISS,
        /** A player provoked a (previously passive) phantom by attacking it. */
        PROVOCATION,
        /** A previously-provoked phantom's provocation window expired and it reverted to passive. */
        PROVOCATION_EXPIRED
    }

    /**
     * Builder-style factory for the common case of an event with full
     * location context, to keep call sites in PhantomEndSpawner/
     * PhantomBehaviorListener readable instead of sixteen positional
     * constructor arguments at every call site.
     */
    static Builder builder(Type type) {
        return new Builder(type);
    }

    static final class Builder {
        private final Type type;
        private UUID playerId;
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

        Builder player(UUID playerId) {
            this.playerId = playerId;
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

        /** Stamps the currently-running build's git commit info (see BuildInfo) onto the finished event. */
        PhantomEvent build(BuildInfo buildInfo) {
            return new PhantomEvent(
                    type, playerId, atMillis, worldName, x, y, z,
                    surfaceMaterial, causeLabel, rollValue,
                    buildInfo.getCommitAbbrev(), buildInfo.isDirty()
            );
        }
    }
}
