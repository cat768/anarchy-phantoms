package com.anarchyphantoms.phantomcontrol;

import org.bukkit.Location;
import org.bukkit.attribute.Attribute;
import org.bukkit.attribute.AttributeInstance;
import org.bukkit.entity.Phantom;
import org.bukkit.entity.Player;
import org.bukkit.util.Vector;

/**
 * Makes a provoked phantom actually fight like it means it.
 *
 * Vanilla phantom AI is built around one lazy swoop attack followed by a long
 * climb-and-circle cooldown before it lines up another pass - fine for the
 * occasional insomnia pest, useless for something we want to be a genuine
 * threat once provoked. {@link PhantomBehaviorListener} only ever decided
 * *whether* a phantom is allowed to target a player at all; nothing in this
 * plugin previously touched how hard or how often it actually attacked once
 * it had a target, so a "provoked" phantom still hit like a normal vanilla
 * one - a single swoop, then several seconds of doing nothing.
 *
 * This class closes that gap for any phantom currently marked provoked by
 * {@link PhantomProvocationTracker}:
 *
 *  - Applies a configurable multiplier to the phantom's ATTACK_DAMAGE
 *    attribute the moment it's provoked, so each connecting swoop actually
 *    hurts instead of being a tickle.
 *  - Runs a per-phantom re-engagement task (via the entity's own
 *    EntityScheduler - see the Folia-safety notes in PhantomSoundListener)
 *    that periodically re-targets the attacker and gives the phantom a
 *    velocity nudge toward them, shortening the effective gap between
 *    attack passes instead of letting vanilla's own back-off timer decide
 *    when it feels like trying again.
 *
 * None of this touches passive/un-provoked phantoms - they're untouched and
 * still can't even acquire a target, per PhantomBehaviorListener.
 */
public final class PhantomAggressionTuner {

    // How often a provoked phantom is nudged back toward its target and has
    // its target re-affirmed. Deliberately shorter than vanilla's own
    // between-swoop pause so the phantom is re-committing to the chase well
    // before it would have drifted off on its own.
    private static final long REENGAGE_INTERVAL_TICKS = 15L; // 0.75s

    // Horizontal/vertical speed applied toward the target on each
    // re-engagement pulse. Phantoms already have their own flight physics;
    // this is a nudge on top of that, not a replacement for it, so it's kept
    // modest to avoid fighting the vanilla swoop arc into something jerky.
    private static final double REENGAGE_NUDGE_SPEED = 0.65;

    private final AnarchyPhantomsPlugin plugin;
    private final PhantomProvocationTracker tracker;
    private final PhantomDebugNotifier debugNotifier;

    public PhantomAggressionTuner(AnarchyPhantomsPlugin plugin, PhantomProvocationTracker tracker) {
        this.plugin = plugin;
        this.tracker = tracker;
        this.debugNotifier = plugin.getDebugNotifier();
    }

    /**
     * Called by {@link PhantomBehaviorListener} the moment a phantom
     * transitions from not-provoked to provoked. Always applies the damage
     * boost, and starts the re-engagement task if that feature is enabled.
     * Safe to call again on an already-tuned phantom: the attribute set is
     * idempotent (always recomputed off the attribute's own unmodified
     * default, never off its current possibly-already-boosted value), and
     * the old re-engagement task simply exits next time it finds the
     * phantom no longer provoked (see isStillActive) - so there's never more
     * than one live task per phantom in practice, since a fresh provocation
     * only happens after the previous one has already expired.
     */
    public void onProvoked(Phantom phantom, Player attacker) {
        applyDamageMultiplier(phantom);
        if (plugin.getSettings().isRelentlessReengagement()) {
            startReengagementTask(phantom, attacker);
        }
    }

    /**
     * Multiplies the phantom's base attack damage attribute by the
     * configured factor. Uses setBaseValue rather than stacking a modifier,
     * so repeated calls (e.g. a re-provocation after the window lapsed and
     * the phantom gets hit again later) don't compound on top of a previous
     * boost - it's always "vanilla base * multiplier", not "current * multiplier".
     */
    private void applyDamageMultiplier(Phantom phantom) {
        double multiplier = plugin.getSettings().getProvokedDamageMultiplier();
        AttributeInstance attackAttribute = phantom.getAttribute(Attribute.ATTACK_DAMAGE);
        if (attackAttribute == null) {
            return; // defensive: this attribute always exists on a Phantom, but never trust it blindly
        }

        // Base the multiplier off whatever base value the attribute already
        // had *before* we've ever touched it, not off getDefaultAttributes()
        // (which reflects vanilla's un-modified default and would ignore
        // any other plugin/datapack that legitimately changes a phantom's
        // base attack damage before this one gets a chance to run).
        // We stash that original base once via PDC-free means: since
        // AttributeInstance has no "was this already boosted" flag of its
        // own, we simply avoid re-multiplying an already-boosted value by
        // only ever computing off the attribute's default (unmodified)
        // value, which AttributeInstance itself tracks separately from the
        // current base value.
        double unmodifiedDefault = attackAttribute.getDefaultValue();
        double boosted = unmodifiedDefault * multiplier;

        if (attackAttribute.getBaseValue() != boosted) {
            attackAttribute.setBaseValue(boosted);
        }
    }

    /**
     * Starts (or restarts) this phantom's own periodic re-engagement pulse
     * via its EntityScheduler. Each pulse re-targets the attacker (in case
     * vanilla AI let the target lapse) and gives the phantom a velocity
     * nudge toward them, so the effective time between attack passes is
     * governed by us, not by vanilla's own leisurely swoop-cooldown timer.
     */
    private void startReengagementTask(Phantom phantom, Player attacker) {
        phantom.getScheduler().runAtFixedRate(
                plugin,
                task -> {
                    if (!isStillActive(phantom, attacker)) {
                        task.cancel();
                        return;
                    }
                    pulse(phantom, attacker);
                },
                null, // retired callback: phantom already gone, nothing to clean up
                REENGAGE_INTERVAL_TICKS,
                REENGAGE_INTERVAL_TICKS
        );
    }

    /**
     * A re-engagement task should keep running as long as: the plugin's
     * passive-until-attacked behavior is still on, this exact phantom is
     * still marked provoked (naturally stops once the provocation window
     * expires, or immediately if the feature is disabled mid-flight), and
     * the attacker is still a valid, online, living target.
     */
    private boolean isStillActive(Phantom phantom, Player attacker) {
        if (!plugin.getSettings().isPassiveUntilAttacked()) {
            return false;
        }
        if (!plugin.getSettings().isRelentlessReengagement()) {
            return false;
        }
        if (!tracker.isProvoked(phantom)) {
            return false;
        }
        return attacker.isOnline() && attacker.isValid() && !attacker.isDead();
    }

    /**
     * One re-engagement pulse: re-affirm the target (cheap no-op if it's
     * already the current target) and nudge velocity toward the attacker so
     * the phantom is always actively closing distance rather than coasting
     * through however much of its circle-back arc vanilla AI had queued up.
     */
    private void pulse(Phantom phantom, Player attacker) {
        if (!phantom.getWorld().equals(attacker.getWorld())) {
            return; // different world (e.g. attacker left The End) - nothing sensible to nudge toward
        }

        if (phantom.getTarget() != attacker) {
            phantom.setTarget(attacker);
        }

        Location phantomLoc = phantom.getLocation();
        Location targetLoc = attacker.getLocation();
        Vector direction = targetLoc.toVector().subtract(phantomLoc.toVector());
        double distanceSquared = direction.lengthSquared();
        if (distanceSquared < 0.01) {
            return; // already essentially on top of the target, nothing to nudge toward
        }

        Vector nudge = direction.normalize().multiply(REENGAGE_NUDGE_SPEED);
        // Blend with existing velocity rather than replacing it outright, so
        // this reads as "pressing the attack harder" rather than teleporting
        // the phantom's momentum every pulse.
        phantom.setVelocity(phantom.getVelocity().multiply(0.4).add(nudge));

        debugNotifier.debug("Phantom at " + formatLocation(phantomLoc)
                + " re-engaged toward " + attacker.getName());
    }

    private static String formatLocation(Location location) {
        return String.format("%.0f,%.0f,%.0f", location.getX(), location.getY(), location.getZ());
    }
}