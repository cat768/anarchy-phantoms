package com.anarchyphantoms.phantomcontrol;

import com.destroystokyo.paper.event.entity.EntityAddToWorldEvent;
import io.papermc.paper.threadedregions.scheduler.ScheduledTask;
import org.bukkit.entity.Phantom;
import org.bukkit.event.EventHandler;
import org.bukkit.event.EventPriority;
import org.bukkit.event.Listener;
import org.bukkit.event.entity.EntityDamageByEntityEvent;
import org.bukkit.event.entity.EntitySpawnEvent;

import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Suppresses the phantom's ambient "screech" sound (and other vocalizations)
 * until that specific phantom has been provoked (attacked by a player).
 *
 * There is no cancellable "entity is about to make a sound" event in the
 * Bukkit/Paper API (an earlier version of this class referenced a
 * io.papermc.paper.event.entity.EntitySoundEvent that does not actually
 * exist in any Paper version). Ambient mob sounds are played server-side
 * from the entity's internal AI/sound logic and are not routed through a
 * Bukkit event at all.
 *
 * Instead, this silences the sound at the source using the standard
 * LivingEntity#setSilent(boolean) API:
 *  - Newly spawned phantoms are silenced immediately.
 *  - A phantom is un-silenced the moment it's marked provoked (on damage).
 *  - Because provocation can be time-limited (see
 *    PluginSettings#getProvokedDurationTicks / PhantomBehaviorListener),
 *    each phantom schedules its own repeating recheck via its
 *    per-entity EntityScheduler (Entity#getScheduler()) rather than a
 *    single global sweep.
 *
 * Folia note: a single repeating task that iterates every loaded phantom
 * (e.g. via a GlobalRegionScheduler or legacy BukkitScheduler task calling
 * world.getEntitiesByClass(...) and then touching each entity) is NOT safe
 * on Folia. Entities are owned by whichever region is currently ticking
 * them, and Folia throws IllegalStateException ("Accessing entity state
 * off owning region's thread") if you read/write entity state from a
 * thread that doesn't own that entity - the global region only owns
 * world/weather/time-level state, not arbitrary entities in it (see
 * https://github.com/PaperMC/Folia/issues/184, closed won't-fix as
 * intended behavior). The legacy BukkitScheduler has the same problem
 * plus is unsupported on Folia outright.
 *
 * The correct fix is Entity#getScheduler(): each phantom's EntityScheduler
 * always runs on the thread that currently owns that specific entity,
 * following it across regions, and on regular Paper it's internally
 * handled to behave like a normal repeating task. So instead of one
 * global "check every phantom" task, every phantom is given its own
 * repeating task the moment it spawns.
 */
public final class PhantomSoundListener implements Listener {

    private static final long RECHECK_INTERVAL_TICKS = 20L; // once per second

    private final AnarchyPhantomsPlugin plugin;
    private final PhantomProvocationTracker tracker;

    /**
     * Phantoms that have a live recheck task, so each has at most one: the
     * add-to-world event can fire again for a phantom whose task is still
     * running (e.g. after it goes through a portal).
     */
    private final Set<UUID> rechecking = ConcurrentHashMap.newKeySet();

    public PhantomSoundListener(AnarchyPhantomsPlugin plugin, PhantomProvocationTracker tracker) {
        this.plugin = plugin;
        this.tracker = tracker;
    }

    /**
     * Freshly spawned phantoms start silent, matching the passive-until-attacked
     * behavior in PhantomBehaviorListener.
     */
    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    public void onPhantomSpawn(EntitySpawnEvent event) {
        if (!(event.getEntity() instanceof Phantom phantom)) {
            return;
        }
        if (!plugin.getSettings().isSilenceScreechUntilAttacked()) {
            return;
        }
        phantom.setSilent(true);
    }

    /**
     * Every phantom entering the world gets a recheck task, so a time-limited
     * provocation window expiring (which fires no event) still gets caught and
     * the phantom re-silenced. Fires for fresh spawns and for phantoms loaded
     * back in with their chunk or after a restart. The latter matter because
     * scheduled tasks don't survive an unload, while "not silent" is saved
     * with the entity: without a new task, a phantom unloaded while provoked
     * would keep screeching after it calmed down.
     */
    @EventHandler(priority = EventPriority.MONITOR)
    public void onPhantomAddedToWorld(EntityAddToWorldEvent event) {
        if (!(event.getEntity() instanceof Phantom phantom)) {
            return;
        }
        if (!plugin.getSettings().isSilenceScreechUntilAttacked()) {
            return;
        }
        syncSilentState(phantom);
        startRecheckTask(phantom);
    }

    /**
     * Schedules this phantom's own periodic re-sync via its EntityScheduler.
     * EntityScheduler guarantees the task callback only ever runs on the
     * thread/region that currently owns this exact entity, following it if
     * it changes regions. If the phantom is removed (killed, unloaded and
     * never rejoins, etc.) before a run, the "retired" callback fires
     * instead and the repeating schedule stops on its own.
     */
    private void startRecheckTask(Phantom phantom) {
        UUID id = phantom.getUniqueId();
        if (!rechecking.add(id)) {
            return; // already running
        }
        ScheduledTask started = phantom.getScheduler().runAtFixedRate(
                plugin,
                task -> {
                    if (!plugin.getSettings().isSilenceScreechUntilAttacked()) {
                        return;
                    }
                    syncSilentState(phantom);
                },
                () -> rechecking.remove(id), // retired: phantom removed/unloaded
                RECHECK_INTERVAL_TICKS,
                RECHECK_INTERVAL_TICKS
        );
        if (started == null) {
            rechecking.remove(id); // phantom already retired, nothing scheduled
        }
    }

    /**
     * The moment a phantom is provoked (same trigger PhantomBehaviorListener
     * uses to mark it hostile), un-silence it so its screech plays normally.
     * Runs at MONITOR priority, after PhantomBehaviorListener has already
     * called tracker.markProvoked(...) for this event.
     */
    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    public void onPhantomDamaged(EntityDamageByEntityEvent event) {
        if (!(event.getEntity() instanceof Phantom phantom)) {
            return;
        }
        if (!plugin.getSettings().isSilenceScreechUntilAttacked()) {
            return;
        }
        if (tracker.isProvoked(phantom)) {
            phantom.setSilent(false);
        }
    }

    private void syncSilentState(Phantom phantom) {
        boolean shouldBeSilent = !tracker.isProvoked(phantom);
        if (phantom.isSilent() != shouldBeSilent) {
            phantom.setSilent(shouldBeSilent);
        }
    }
}