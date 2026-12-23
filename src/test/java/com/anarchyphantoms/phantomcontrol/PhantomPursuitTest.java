package com.anarchyphantoms.phantomcontrol;

import com.destroystokyo.paper.event.entity.EntityAddToWorldEvent;
import io.papermc.paper.event.entity.EntityKnockbackEvent;
import io.papermc.paper.event.entity.EntityPushedByEntityAttackEvent;
import org.bukkit.GameMode;
import org.bukkit.Location;
import org.bukkit.Material;
import org.bukkit.attribute.Attribute;
import org.bukkit.attribute.AttributeInstance;
import org.bukkit.entity.Phantom;
import org.bukkit.util.Vector;
import org.junit.jupiter.api.Test;
import org.mockbukkit.mockbukkit.entity.PhantomMock;
import org.mockbukkit.mockbukkit.entity.PlayerMock;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Regression coverage for "provoked phantoms in The End never fight back".
 *
 * Root cause, confirmed against the Paper 1.21.9 server bytecode:
 *
 *  - Vanilla's PhantomSweepAttackGoal#stop() calls setTarget(null) at the
 *    end of every swoop, whether it connected or was aborted (being hit
 *    mid-swoop, hurtTime > 0, aborts it). The phantom then relies on
 *    PhantomAttackPlayerTargetGoal to find a player again.
 *  - On Paper that scan skips any player who isn't an insomniac (no sleep
 *    for 3+ in-game days) while phantoms-only-attack-insomniacs is true,
 *    the default. Players fighting End phantoms are generally not
 *    insomniacs, so once the target is dropped vanilla never re-acquires
 *    one, and a provoked phantom just circles.
 *
 * So the plugin has to re-arm the target itself for as long as the phantom
 * is provoked, on every hit and not only the first, and including phantoms
 * whose provocation outlived the in-memory task (chunk unload or restart).
 *
 * The contact bite (PhantomAggressionTuner#tryContactBite) isn't covered
 * here: MockBukkit doesn't implement LivingEntity#attack for mobs. It was
 * verified on a live Paper 1.21.9 server with a bot instead.
 *
 * "Vanilla dropping the target" is simulated with phantom.setTarget(null),
 * which is exactly what PhantomSweepAttackGoal#stop() does.
 */
class PhantomPursuitTest extends PluginTestBase {

    /** Comfortably more than one re-engagement interval. */
    private static final long A_FEW_PULSES = 40L;

    private PhantomMock spawnPhantom() {
        setFloor(endWorld, 63, Material.END_STONE);
        Location loc = new Location(endWorld, 0.5, 80, 0.5);
        return (PhantomMock) endWorld.spawn(loc, Phantom.class);
    }

    private PlayerMock playerInTheEnd() {
        PlayerMock player = server.addPlayer();
        player.teleport(new Location(endWorld, 0.5, 64, 0.5));
        return player;
    }

    @Test
    void provokedPhantomReTargetsItsAttackerAfterVanillaDropsTheTargetPostSwoop() {
        // Re-acquiring the attacker after a swoop must not depend on the
        // optional velocity-nudge setting: without it a provoked phantom
        // gets at most one swoop and then gives up.
        plugin.getConfig().set("phantoms.relentless-reengagement", false);
        plugin.getSettings().reload();

        PhantomMock phantom = spawnPhantom();
        PlayerMock attacker = playerInTheEnd();

        phantom.simulateDamage(2.0, attacker);
        assertSame(attacker, phantom.getTarget(), "The first hit must point the phantom at its attacker");

        phantom.setTarget(null); // vanilla PhantomSweepAttackGoal#stop()
        server.getScheduler().performTicks(A_FEW_PULSES);

        assertSame(attacker, phantom.getTarget(),
                "A provoked phantom must go back after its attacker once vanilla drops the target after a swoop");
    }

    @Test
    void hittingAnAlreadyProvokedPhantomPointsItAtTheNewAttacker() {
        PhantomMock phantom = spawnPhantom();
        PlayerMock first = playerInTheEnd();
        PlayerMock second = playerInTheEnd();

        phantom.simulateDamage(2.0, first);
        phantom.setTarget(null); // swoop ended
        phantom.simulateDamage(2.0, second);

        assertSame(second, phantom.getTarget(),
                "Every player hit must engage the phantom, not only the hit that first provoked it");
    }

    @Test
    void phantomWithAStaleProvokedFlagFightsBackWhenHitAgain() {
        // A phantom provoked before a chunk unload or restart comes back with
        // its PDC "provoked" flag still set but none of its in-memory tasks.
        // Before the fix nothing ever cleared that flag, and a hit on a
        // flagged phantom counted as "not a new provocation" and did nothing.
        PhantomMock phantom = spawnPhantom();
        long longAgo = endWorld.getGameTime() - plugin.getSettings().getProvokedDurationTicks() - 1_000L;
        plugin.getProvocationTracker().markProvoked(phantom, longAgo);

        PlayerMock attacker = playerInTheEnd();
        phantom.simulateDamage(2.0, attacker);
        assertSame(attacker, phantom.getTarget(), "A hit must engage the phantom even if a stale flag was left behind");

        phantom.setTarget(null);
        server.getScheduler().performTicks(A_FEW_PULSES);
        assertSame(attacker, phantom.getTarget(), "...and it must keep coming back after each swoop");
    }

    @Test
    void provokedDamageBoostMultipliesThePhantomsRealAttackDamage() {
        // The boost used to overwrite the base value with
        // generic-attribute-default (2) * multiplier. That happens to be right
        // for a size-0 phantom (base 2), but a bigger phantom's base is
        // 6 + size (Phantom#updatePhantomSizeInfo), so it came out weaker
        // when provoked. The boost must scale whatever the real base is.
        PhantomMock phantom = spawnPhantom();
        phantom.registerAttribute(Attribute.ATTACK_DAMAGE);
        AttributeInstance attack = phantom.getAttribute(Attribute.ATTACK_DAMAGE);
        attack.setBaseValue(7.0); // a size-1 phantom
        double multiplier = plugin.getSettings().getProvokedDamageMultiplier();

        phantom.simulateDamage(2.0, playerInTheEnd());

        assertEquals(7.0 * multiplier, attack.getValue(), 0.001,
                "Provoked damage must be the phantom's own attack damage times provoked-damage-multiplier");
        assertEquals(7.0, attack.getBaseValue(), 0.001,
                "The boost must not overwrite the phantom's base value, so it can be undone");
    }

    @Test
    void repeatedHitsDoNotStackTheDamageBoost() {
        PhantomMock phantom = spawnPhantom();
        phantom.registerAttribute(Attribute.ATTACK_DAMAGE);
        AttributeInstance attack = phantom.getAttribute(Attribute.ATTACK_DAMAGE);
        attack.setBaseValue(6.0);
        double multiplier = plugin.getSettings().getProvokedDamageMultiplier();
        PlayerMock attacker = playerInTheEnd();

        phantom.simulateDamage(1.0, attacker);
        phantom.simulateDamage(1.0, attacker);
        phantom.simulateDamage(1.0, attacker);

        assertEquals(6.0 * multiplier, attack.getValue(), 0.001);
    }

    @Test
    void phantomReloadedMidProvocationResumesThePursuit() {
        // Scheduled tasks die with an unloaded entity; its PDC doesn't.
        // Simulate a reload: provoked state in PDC, no live controller task
        // (written directly, not via a hit), then Paper's add-to-world event.
        PhantomMock phantom = spawnPhantom();
        PlayerMock attacker = playerInTheEnd();
        PhantomProvocationTracker tracker = plugin.getProvocationTracker();
        tracker.markProvoked(phantom, endWorld.getGameTime());
        tracker.setLastAttacker(phantom, attacker.getUniqueId());

        server.getPluginManager().callEvent(new EntityAddToWorldEvent(phantom, endWorld));
        server.getScheduler().performTicks(A_FEW_PULSES);

        assertSame(attacker, phantom.getTarget(), "A phantom reloaded mid-provocation must pick its fight back up");
    }

    @Test
    void phantomReloadedAfterItsWindowLapsedRevertsToPassive() {
        PhantomMock phantom = spawnPhantom();
        PlayerMock attacker = playerInTheEnd();
        PhantomProvocationTracker tracker = plugin.getProvocationTracker();
        long longAgo = endWorld.getGameTime() - plugin.getSettings().getProvokedDurationTicks() - 1_000L;
        tracker.markProvoked(phantom, longAgo);
        tracker.setLastAttacker(phantom, attacker.getUniqueId());

        server.getPluginManager().callEvent(new EntityAddToWorldEvent(phantom, endWorld));
        server.getScheduler().performTicks(A_FEW_PULSES);

        assertFalse(tracker.isProvoked(phantom), "A lapsed flag left over from before the unload must be cleared");
        assertNull(phantom.getTarget());
    }

    @Test
    void whenTheProvocationWindowLapsesThePhantomCalmsDownAndLosesItsBoost() {
        PhantomMock phantom = spawnPhantom();
        phantom.registerAttribute(Attribute.ATTACK_DAMAGE);
        AttributeInstance attack = phantom.getAttribute(Attribute.ATTACK_DAMAGE);
        attack.setBaseValue(6.0);
        PlayerMock attacker = playerInTheEnd();

        phantom.simulateDamage(2.0, attacker);
        assertTrue(attack.getValue() > 6.0, "precondition: boosted while provoked");

        endWorld.setGameTime(endWorld.getGameTime() + plugin.getSettings().getProvokedDurationTicks() + 1);
        server.getScheduler().performTicks(A_FEW_PULSES);

        assertFalse(plugin.getProvocationTracker().isProvoked(phantom));
        assertNull(phantom.getTarget(), "A phantom whose provocation lapsed must let go of its target");
        assertEquals(6.0, attack.getValue(), 0.001, "The damage boost must come off when provocation ends");
    }

    @Test
    void changingTheTimeOfDayDoesNotEndAProvocation() {
        PhantomMock phantom = spawnPhantom();
        PlayerMock attacker = playerInTheEnd();
        phantom.simulateDamage(2.0, attacker);

        // e.g. /time add, or players sleeping through the night
        endWorld.setFullTime(endWorld.getFullTime() + plugin.getSettings().getProvokedDurationTicks() + 1);
        server.getScheduler().performTicks(A_FEW_PULSES);

        assertTrue(plugin.getProvocationTracker().isProvoked(phantom));
    }

    @Test
    void provocationStillLapsesWhileTheTimeOfDayStandsStill() {
        PhantomMock phantom = spawnPhantom();
        PlayerMock attacker = playerInTheEnd();
        long frozen = endWorld.getFullTime();
        phantom.simulateDamage(2.0, attacker);

        // Daylight cycle off: game time runs on, the day/night clock doesn't.
        endWorld.setGameTime(endWorld.getGameTime() + plugin.getSettings().getProvokedDurationTicks() + 1);
        endWorld.setFullTime(frozen);
        server.getScheduler().performTicks(A_FEW_PULSES);

        assertFalse(plugin.getProvocationTracker().isProvoked(phantom));
    }

    @Test
    void phantomStampedInTheFutureByAnOlderBuildCalmsDown() {
        // Older builds stamped the day/night clock, which can be far ahead of game time.
        PhantomMock phantom = spawnPhantom();
        PhantomProvocationTracker tracker = plugin.getProvocationTracker();
        tracker.markProvoked(phantom, endWorld.getGameTime() + 1_000_000L);

        server.getPluginManager().callEvent(new EntityAddToWorldEvent(phantom, endWorld));
        server.getScheduler().performTicks(A_FEW_PULSES);

        assertFalse(tracker.isProvoked(phantom));
    }

    @Test
    void creativePlayersAreNotChased() {
        // Vanilla never lets a mob attack a creative/spectator player, so
        // re-arming such a target would only make the phantom hover at them.
        PhantomMock phantom = spawnPhantom();
        PlayerMock attacker = playerInTheEnd();
        phantom.simulateDamage(2.0, attacker);

        attacker.setGameMode(GameMode.CREATIVE);
        phantom.setTarget(null);
        server.getScheduler().performTicks(A_FEW_PULSES);

        assertNull(phantom.getTarget());
    }

    private static EntityPushedByEntityAttackEvent knockback(PhantomMock phantom, PlayerMock source) {
        return new EntityPushedByEntityAttackEvent(phantom, EntityKnockbackEvent.Cause.ENTITY_ATTACK, source,
                new Vector(0.4, 0.1, 0));
    }

    @Test
    void provokedPhantomIsNotKnockedBackByPlayers() {
        // Knockback on top of vanilla's swoop abort carries a phantom out of
        // reach of a player who keeps swinging, so it almost never lands a hit.
        PhantomMock phantom = spawnPhantom();
        PlayerMock attacker = playerInTheEnd();
        phantom.simulateDamage(2.0, attacker);

        EntityPushedByEntityAttackEvent event = knockback(phantom, attacker);
        server.getPluginManager().callEvent(event);

        assertTrue(event.isCancelled());
    }

    @Test
    void unprovokedPhantomIsStillKnockedBack() {
        PhantomMock phantom = spawnPhantom();
        EntityPushedByEntityAttackEvent event = knockback(phantom, playerInTheEnd());
        server.getPluginManager().callEvent(event);

        assertFalse(event.isCancelled());
    }

    @Test
    void knockbackIsVanillaWhenRelentlessReengagementIsOff() {
        plugin.getConfig().set("phantoms.relentless-reengagement", false);
        plugin.getSettings().reload();
        PhantomMock phantom = spawnPhantom();
        PlayerMock attacker = playerInTheEnd();
        phantom.simulateDamage(2.0, attacker);

        EntityPushedByEntityAttackEvent event = knockback(phantom, attacker);
        server.getPluginManager().callEvent(event);

        assertFalse(event.isCancelled());
    }

    @Test
    void unprovokedPhantomIsNeverGivenATarget() {
        PhantomMock phantom = spawnPhantom();
        playerInTheEnd();

        server.getScheduler().performTicks(A_FEW_PULSES);

        assertNull(phantom.getTarget(), "Nothing may point an unprovoked phantom at a player");
    }
}
