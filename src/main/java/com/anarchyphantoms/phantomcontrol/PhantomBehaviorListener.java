package com.anarchyphantoms.phantomcontrol;

import com.destroystokyo.paper.event.entity.EntityAddToWorldEvent;
import io.papermc.paper.event.entity.EntityPushedByEntityAttackEvent;
import org.bukkit.entity.Entity;
import org.bukkit.entity.Phantom;
import org.bukkit.entity.Player;
import org.bukkit.entity.Projectile;
import org.bukkit.event.EventHandler;
import org.bukkit.event.EventPriority;
import org.bukkit.event.Listener;
import org.bukkit.event.entity.EntityDamageByEntityEvent;
import org.bukkit.event.entity.EntitySpawnEvent;
import org.bukkit.event.entity.EntityTargetEvent;
import org.bukkit.event.entity.EntityTargetLivingEntityEvent;

/**
 * Keeps phantoms passive (non-targeting) until a player actually attacks one.
 * Once attacked, that specific phantom becomes hostile for the configured
 * provocation window, and PhantomAggressionTuner keeps it attacking.
 */
public final class PhantomBehaviorListener implements Listener {

    private final AnarchyPhantomsPlugin plugin;
    private final PhantomProvocationTracker tracker;
    private final PhantomDebugNotifier debugNotifier;
    private final PhantomStatsTracker statsTracker;
    private final PhantomAggressionTuner aggressionTuner;

    public PhantomBehaviorListener(AnarchyPhantomsPlugin plugin, PhantomProvocationTracker tracker) {
        this.plugin = plugin;
        this.tracker = tracker;
        this.debugNotifier = plugin.getDebugNotifier();
        this.statsTracker = plugin.getStatsTracker();
        this.aggressionTuner = new PhantomAggressionTuner(plugin, tracker);
    }

    /**
     * Newly spawned phantoms start passive: no AI target, just no aggression.
     * We don't alter pathfinding/flight, only targeting, so they still fly
     * around and behave visually like phantoms.
     */
    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    public void onPhantomSpawn(EntitySpawnEvent event) {
        if (!(event.getEntity() instanceof Phantom phantom)) {
            return;
        }
        if (!plugin.getSettings().isPassiveUntilAttacked()) {
            return;
        }
        // Ensure freshly spawned phantoms have no lingering target (PDC is
        // empty on a new entity, so it's already not-provoked).
        phantom.setTarget(null);
    }

    /**
     * A phantom coming back into the world (chunk load, server restart)
     * keeps its PDC provoked flag but loses every scheduled task, including
     * the one that keeps it attacking and the one that ends its provocation.
     * Hand it back to the aggression tuner, which resumes the pursuit if the
     * window is still open, or reverts the phantom to passive if it lapsed
     * while unloaded. Fires on fresh spawns too, where the flag is never set.
     */
    @EventHandler(priority = EventPriority.MONITOR)
    public void onPhantomAddedToWorld(EntityAddToWorldEvent event) {
        if (!(event.getEntity() instanceof Phantom phantom)) {
            return;
        }
        if (!plugin.getSettings().isPassiveUntilAttacked()) {
            return;
        }
        aggressionTuner.resume(phantom);
    }

    /**
     * Prevents an un-provoked phantom from acquiring a target at all. This is
     * what actually keeps it from being hostile: even though vanilla AI tries
     * to target nearby players, we veto that target selection until the
     * phantom has been attacked.
     */
    @EventHandler(priority = EventPriority.HIGH, ignoreCancelled = true)
    public void onPhantomTarget(EntityTargetLivingEntityEvent event) {
        if (!(event.getEntity() instanceof Phantom phantom)) {
            return;
        }
        if (!plugin.getSettings().isPassiveUntilAttacked()) {
            return;
        }

        if (!isCurrentlyProvoked(phantom)) {
            event.setCancelled(true);
        }
    }

    @EventHandler(priority = EventPriority.HIGH, ignoreCancelled = true)
    public void onPhantomTargetGeneric(EntityTargetEvent event) {
        // Catches non-living target reasons too (e.g. targeting a block or other
        // entity type in future versions); phantoms should only ever target
        // living entities, but we guard defensively.
        if (event instanceof EntityTargetLivingEntityEvent) {
            return; // already handled above with more specific event
        }
        if (!(event.getEntity() instanceof Phantom phantom)) {
            return;
        }
        if (!plugin.getSettings().isPassiveUntilAttacked()) {
            return;
        }
        if (!isCurrentlyProvoked(phantom)) {
            event.setCancelled(true);
        }
    }

    /**
     * When a phantom takes damage from a player (directly, or via a projectile
     * fired by a player), provoke it and point it at that player.
     *
     * This runs on every player hit, not only the first. An already-provoked
     * phantom still needs re-engaging: vanilla drops its target after each
     * swoop (see PhantomAggressionTuner), a different player may be the one
     * hitting it now, and its controller task may have been lost to a chunk
     * unload. Only the passive-to-aggressive transition is reported to
     * debug output and stats.
     */
    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    public void onPhantomDamaged(EntityDamageByEntityEvent event) {
        if (!(event.getEntity() instanceof Phantom phantom)) {
            return;
        }

        Player attacker = resolvePlayerAttacker(event.getDamager());
        if (attacker == null) {
            return;
        }

        // Window-aware rather than the raw PDC flag: a flag left behind by
        // a lapsed provocation must count as a fresh one.
        boolean newlyProvoked = !isCurrentlyProvoked(phantom);
        // getGameTime(), not getFullTime(): the latter is the day/night clock,
        // which /time set moves and which stops with the daylight cycle.
        tracker.markProvoked(phantom, phantom.getWorld().getGameTime());
        tracker.setLastAttacker(phantom, attacker.getUniqueId());

        // Point it at whoever just hit it, immediately. A plugin-set target
        // doesn't fire EntityTargetEvent, and the phantom is already marked
        // provoked above, so nothing vetoes this.
        phantom.setTarget(attacker);
        aggressionTuner.engage(phantom);

        if (newlyProvoked) {
            debugNotifier.becameAggressive(phantom.getLocation(), "attacked by player " + attacker.getName());
            statsTracker.recordProvocation(attacker, phantom.getLocation(), "attacked by player " + attacker.getName());
        }
    }

    /**
     * A provoked phantom isn't knocked back by players' hits (with
     * relentless-reengagement). Each hit already makes vanilla abort the
     * swoop in progress; the knockback on top carries the phantom out of
     * reach, so a player who keeps swinging is almost never touched.
     * Without the knockback, the phantom's dive carries it through to the
     * player, where PhantomAggressionTuner's contact bite can land.
     *
     * Paper fires its knockback-by-entity event as a subclass of this one,
     * so this catches melee and projectile knockback without using the
     * deprecated-for-removal Bukkit/destroystokyo event classes.
     */
    @EventHandler(priority = EventPriority.HIGH, ignoreCancelled = true)
    public void onPhantomKnockback(EntityPushedByEntityAttackEvent event) {
        if (!(event.getEntity() instanceof Phantom phantom)) {
            return;
        }
        if (!plugin.getSettings().isPassiveUntilAttacked() || !plugin.getSettings().isRelentlessReengagement()) {
            return;
        }
        if (resolvePlayerAttacker(event.getPushedBy()) == null) {
            return;
        }
        if (isCurrentlyProvoked(phantom)) {
            event.setCancelled(true);
        }
    }

    /**
     * Resolves the actual attacking player from a damage source, unwrapping
     * projectiles (arrows, tridents, etc.) to find the shooter if it was a player.
     */
    private Player resolvePlayerAttacker(Entity damager) {
        if (damager instanceof Player player) {
            return player;
        }
        if (damager instanceof Projectile projectile) {
            if (projectile.getShooter() instanceof Player player) {
                return player;
            }
        }
        return null;
    }

    /**
     * A phantom is "currently" provoked if it has been marked provoked and,
     * when a finite provocation window is configured, that window has not
     * yet elapsed.
     */
    private boolean isCurrentlyProvoked(Phantom phantom) {
        return tracker.isCurrentlyProvoked(phantom, phantom.getWorld().getGameTime(),
                plugin.getSettings().getProvokedDurationTicks());
    }
}
