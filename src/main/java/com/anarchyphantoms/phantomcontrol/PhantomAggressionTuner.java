package com.anarchyphantoms.phantomcontrol;

import io.papermc.paper.threadedregions.scheduler.ScheduledTask;
import org.bukkit.Effect;
import org.bukkit.GameMode;
import org.bukkit.Location;
import org.bukkit.NamespacedKey;
import org.bukkit.attribute.Attribute;
import org.bukkit.attribute.AttributeInstance;
import org.bukkit.attribute.AttributeModifier;
import org.bukkit.entity.Phantom;
import org.bukkit.entity.Player;
import org.bukkit.util.Vector;

import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Drives a provoked phantom so that it actually keeps attacking.
 *
 * <h2>Why this is needed</h2>
 * Vanilla phantom AI (checked against the Paper 1.21.9 server bytecode, and
 * measured with a bot on a live 1.21.9 server):
 * <ul>
 *   <li>{@code PhantomSweepAttackGoal#stop()} calls {@code setTarget(null)}
 *       at the end of <em>every</em> swoop, whether it connected or not.
 *       The phantom then depends on {@code PhantomAttackPlayerTargetGoal} to
 *       find a player again, and on Paper that scan skips anyone who isn't
 *       an insomniac while {@code phantoms-only-attack-insomniacs} is true,
 *       the default. Players in The End generally aren't insomniacs.</li>
 *   <li>The same goal aborts the swoop as soon as the phantom is hurt
 *       ({@code hurtTime > 0}), and the hit's knockback carries it away. So
 *       a player who fights back cancels nearly every attack: a phantom
 *       being fought landed 1-2 hits in 40 seconds, against ~15-20 when
 *       left alone after one hit.</li>
 * </ul>
 *
 * <h2>What it does</h2>
 * <ul>
 *   <li>{@link #engage} (every player hit): applies the damage boost and
 *       makes sure the phantom's controller is running.</li>
 *   <li>The controller (one per phantom, run every tick on the phantom's
 *       own EntityScheduler for Folia safety; see PhantomSoundListener):
 *       <ul>
 *         <li>always: re-targets the last attacker whenever vanilla has
 *             dropped the target. Without this a provoked phantom gets at
 *             most one swoop, so it isn't optional;</li>
 *         <li>with {@code relentless-reengagement}: bites the attacker on
 *             contact even when vanilla aborted the swoop, and periodically
 *             nudges the phantom toward them;</li>
 *         <li>when the provocation window lapses: reverts the phantom to
 *             passive and removes the boost.</li>
 *       </ul></li>
 *   <li>{@link #resume} restarts the controller for a phantom that comes
 *       back into the world (chunk load, restart) still provoked. Scheduled
 *       tasks don't survive an entity being unloaded; its PDC does.</li>
 * </ul>
 */
public final class PhantomAggressionTuner {

    // The controller runs every tick while a phantom is provoked: contact
    // with the attacker lasts only a tick or two, so the bite check can't be
    // sampled any coarser. Everything it does per tick is a few field reads
    // and one bounding-box test, for the handful of phantoms a player has
    // provoked at once.
    private static final long CONTROLLER_PERIOD_TICKS = 1L;

    // How long a provoked phantom is left without a target before it's
    // re-armed. Not zero on purpose: PhantomAttackStrategyGoal only resets
    // its swoop timer (to ~10 ticks) when it stops and restarts, and the
    // goal selector only notices the dropped target on its next evaluation
    // (every other tick). Re-arming on the very next tick skips that
    // restart and leaves the phantom on vanilla's 8-11 s swoop cooldown
    // instead; measured on Paper 1.21.9, that halved how often it attacked.
    private static final int RETARGET_DELAY_TICKS = 4;

    // How often a provoked phantom is nudged toward its attacker
    // (relentless-reengagement).
    private static final int NUDGE_INTERVAL_TICKS = 15; // 0.75s

    // Speed applied toward the target on each nudge. Phantoms already have
    // their own flight physics; this is a nudge on top of that, so it's kept
    // modest to avoid fighting the swoop arc.
    private static final double REENGAGE_NUDGE_SPEED = 0.65;

    // Minimum gap between two contact bites from the same phantom. Matches
    // a player's own hurt-invulnerability window, so a bite never lands
    // inside the i-frames of the previous one.
    private static final int BITE_COOLDOWN_TICKS = 20;

    // Vanilla's swoop hit test inflates the phantom's box by this much
    // (PhantomSweepAttackGoal#tick). The bite uses the same reach.
    private static final double BITE_REACH = 0.2;

    private final AnarchyPhantomsPlugin plugin;
    private final PhantomProvocationTracker tracker;
    private final PhantomDebugNotifier debugNotifier;
    private final PhantomStatsTracker statsTracker;
    private final NamespacedKey damageBoostKey;

    /**
     * Live controllers by phantom entity UUID, so there's never more than
     * one per phantom. Each entry is only touched from that phantom's own
     * EntityScheduler thread once created.
     */
    private final Map<UUID, ControllerState> controllers = new ConcurrentHashMap<>();

    /** Per-phantom controller bookkeeping. */
    private static final class ControllerState {
        int ticksRun;
        int ticksWithoutTarget;
        int lastBiteTick = -BITE_COOLDOWN_TICKS;
    }

    public PhantomAggressionTuner(AnarchyPhantomsPlugin plugin, PhantomProvocationTracker tracker) {
        this.plugin = plugin;
        this.tracker = tracker;
        this.debugNotifier = plugin.getDebugNotifier();
        this.statsTracker = plugin.getStatsTracker();
        this.damageBoostKey = new NamespacedKey(plugin, "provoked_damage_boost");
    }

    /**
     * Called by {@link PhantomBehaviorListener} on every player hit that
     * (re)provokes a phantom. Safe to call any number of times: the damage
     * boost is a single keyed modifier that's replaced, not stacked, and the
     * controller task is only started if this phantom doesn't have one yet.
     */
    public void engage(Phantom phantom) {
        applyDamageBoost(phantom);
        ensureController(phantom);
    }

    /**
     * Restarts the controller for a phantom that is (re)added to the world
     * still carrying a provoked flag. If the window has already lapsed, the
     * controller's first run reverts the phantom to passive and cleans up.
     */
    public void resume(Phantom phantom) {
        if (tracker.isProvoked(phantom)) {
            ensureController(phantom);
        }
    }

    /**
     * Applies provoked-damage-multiplier as a single keyed MULTIPLY_SCALAR_1
     * modifier on top of the phantom's own attack damage, replacing any
     * earlier copy. (That's 2 for a size-0 phantom, which is every phantom
     * this plugin spawns: vanilla only sets 6 + size when the size changes
     * away from the default. Measured on Paper 1.21.9.) A modifier rather
     * than a rewritten base value doesn't stack, scales whatever the real
     * base is, picks up a changed multiplier after /ap reload on the next
     * hit, and lets {@link #removeDamageBoost} undo it exactly when
     * provocation ends.
     */
    private void applyDamageBoost(Phantom phantom) {
        AttributeInstance attack = phantom.getAttribute(Attribute.ATTACK_DAMAGE);
        if (attack == null) {
            return;
        }
        attack.removeModifier(damageBoostKey);
        double multiplier = plugin.getSettings().getProvokedDamageMultiplier();
        if (multiplier != 1.0) {
            attack.addModifier(new AttributeModifier(damageBoostKey, multiplier - 1.0,
                    AttributeModifier.Operation.MULTIPLY_SCALAR_1));
        }
    }

    private void removeDamageBoost(Phantom phantom) {
        AttributeInstance attack = phantom.getAttribute(Attribute.ATTACK_DAMAGE);
        if (attack != null) {
            attack.removeModifier(damageBoostKey);
        }
    }

    private void ensureController(Phantom phantom) {
        ControllerState state = new ControllerState();
        if (controllers.putIfAbsent(phantom.getUniqueId(), state) != null) {
            return; // already running
        }
        scheduleNextRun(phantom, state);
    }

    /**
     * The controller is a chain of one-shot delayed runs rather than a
     * fixed-rate task: each run schedules the next only while the phantom
     * should stay controlled, so stopping is just not rescheduling (no
     * cancel() bookkeeping), and the retired callback covers the phantom
     * being removed or unloaded in between.
     */
    private void scheduleNextRun(Phantom phantom, ControllerState state) {
        UUID id = phantom.getUniqueId();
        ScheduledTask next = phantom.getScheduler().runDelayed(
                plugin,
                task -> {
                    if (controllerRun(phantom, state)) {
                        scheduleNextRun(phantom, state);
                    } else {
                        controllers.remove(id, state);
                    }
                },
                () -> controllers.remove(id, state), // retired: phantom removed/unloaded
                CONTROLLER_PERIOD_TICKS
        );
        if (next == null) {
            controllers.remove(id, state); // phantom already retired, nothing scheduled
        }
    }

    /** One controller run. Returns whether the controller should keep running. */
    private boolean controllerRun(Phantom phantom, ControllerState state) {
        state.ticksRun++;
        PluginSettings settings = plugin.getSettings();
        if (!settings.isPassiveUntilAttacked()) {
            return false; // provocation is meaningless with the feature off: vanilla AI governs
        }

        long now = phantom.getWorld().getGameTime();
        if (!tracker.isCurrentlyProvoked(phantom, now, settings.getProvokedDurationTicks())) {
            if (tracker.isProvoked(phantom)) {
                revertToPassive(phantom);
            }
            return false;
        }

        Player attacker = resolveAttacker(phantom);
        if (attacker == null) {
            return true; // offline, dead, elsewhere: stay provoked and wait for them
        }

        if (phantom.getTarget() != null) {
            state.ticksWithoutTarget = 0;
        } else if (++state.ticksWithoutTarget >= RETARGET_DELAY_TICKS) {
            // Vanilla dropped the target at the end of a swoop and (on Paper,
            // for a non-insomniac) won't pick it back up on its own.
            state.ticksWithoutTarget = 0;
            phantom.setTarget(attacker);
            debugNotifier.debug("Phantom at " + formatLocation(phantom.getLocation())
                    + " re-targeted " + attacker.getName() + " after its swoop ended");
        }

        if (settings.isRelentlessReengagement()) {
            tryContactBite(phantom, attacker, state);
            if (state.ticksRun % NUDGE_INTERVAL_TICKS == 0) {
                nudgeToward(phantom, attacker);
            }
        }
        return true;
    }

    /**
     * Bites the attacker if the phantom is touching them, using vanilla's own
     * swoop hit test and hit (Mob#doHurtTarget, via LivingEntity#attack).
     *
     * Needed because vanilla only bites at the end of an uninterrupted swoop,
     * and PhantomSweepAttackGoal aborts the swoop whenever the phantom is
     * hurt (hurtTime > 0). A player who keeps hitting back therefore cancels
     * nearly every attack: measured on Paper 1.21.9, a phantom being fought
     * landed 1-2 hits in 40 seconds, against ~15-20 when left alone.
     */
    private void tryContactBite(Phantom phantom, Player attacker, ControllerState state) {
        if (state.ticksRun - state.lastBiteTick < BITE_COOLDOWN_TICKS) {
            return;
        }
        if (!phantom.getBoundingBox().expand(BITE_REACH).overlaps(attacker.getBoundingBox())) {
            return;
        }
        state.lastBiteTick = state.ticksRun;
        phantom.attack(attacker);
        if (!phantom.isSilent()) {
            phantom.getWorld().playEffect(phantom.getLocation(), Effect.PHANTOM_BITE, 0);
        }
        debugNotifier.debug("Phantom at " + formatLocation(phantom.getLocation())
                + " bit " + attacker.getName() + " on contact");
    }

    /**
     * The provocation window just lapsed: clear tracked state, take the
     * boost off, drop the target, and report the transition once.
     */
    private void revertToPassive(Phantom phantom) {
        // Read before clearProvoked() wipes it: the calm-down is logged
        // against the player it was angry at, next to their provocation.
        UUID provokerId = tracker.getLastAttacker(phantom);
        Player provoker = provokerId != null ? plugin.getServer().getPlayer(provokerId) : null;

        tracker.clearProvoked(phantom);
        removeDamageBoost(phantom);
        phantom.setTarget(null);
        debugNotifier.becamePassive(phantom.getLocation(), "provocation window expired");
        statsTracker.recordProvocationExpired(phantom.getLocation(), "provocation window expired",
                provokerId, provoker != null ? provoker.getName() : null);
    }

    /**
     * The player this phantom should be going after: its most recent
     * attacker, if they're online, alive, attackable, and in this phantom's
     * world and (on Folia) region. Looked up by UUID each time rather than
     * held as a Player reference, so it survives the attacker relogging and
     * the phantom being reloaded.
     */
    private Player resolveAttacker(Phantom phantom) {
        UUID attackerId = tracker.getLastAttacker(phantom);
        if (attackerId == null) {
            return null;
        }
        Player attacker = plugin.getServer().getPlayer(attackerId);
        if (attacker == null || !attacker.isOnline() || attacker.isDead()) {
            return null;
        }
        // Folia: an entity owned by another region can't be touched from this
        // thread. Always true on Paper's main thread.
        if (!plugin.getServer().isOwnedByCurrentRegion(attacker)) {
            return null;
        }
        if (!attacker.getWorld().equals(phantom.getWorld())) {
            return null;
        }
        GameMode mode = attacker.getGameMode();
        if (mode == GameMode.CREATIVE || mode == GameMode.SPECTATOR) {
            return null; // vanilla never lets a mob attack these anyway
        }
        return attacker;
    }

    /**
     * Blends the phantom's velocity toward its attacker, so it presses the
     * attack instead of coasting through a long circle-back arc.
     */
    private void nudgeToward(Phantom phantom, Player attacker) {
        Vector direction = attacker.getLocation().toVector().subtract(phantom.getLocation().toVector());
        if (direction.lengthSquared() < 0.01) {
            return; // already on top of the target
        }
        Vector nudge = direction.normalize().multiply(REENGAGE_NUDGE_SPEED);
        phantom.setVelocity(phantom.getVelocity().multiply(0.4).add(nudge));
    }

    private static String formatLocation(Location location) {
        return String.format("%.0f,%.0f,%.0f", location.getX(), location.getY(), location.getZ());
    }
}
