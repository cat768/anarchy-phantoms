package com.anarchyphantoms.phantomcontrol;

import org.bukkit.Location;
import org.bukkit.Material;
import org.bukkit.attribute.Attribute;
import org.bukkit.entity.Phantom;
import org.bukkit.event.entity.EntityTargetLivingEntityEvent;
import org.junit.jupiter.api.Test;
import org.mockbukkit.mockbukkit.entity.PhantomMock;
import org.mockbukkit.mockbukkit.entity.PlayerMock;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Behavioral coverage for {@link PhantomBehaviorListener}: "passive until
 * attacked" is the plugin's headline feature, and previously had zero
 * assertions anywhere in CI - only that the server didn't crash while the
 * listener was registered.
 *
 * These tests fire the real EntityTargetLivingEntityEvent and
 * EntityDamageByEntityEvent through the mock PluginManager, exactly as
 * Paper would when a phantom's AI tries to acquire a target or a player
 * lands a hit, and assert on event.isCancelled() / phantom.getTarget().
 */
class PhantomBehaviorListenerTest extends PluginTestBase {

    private Phantom spawnPhantom() {
        setFloor(endWorld, 63, Material.END_STONE);
        Location loc = new Location(endWorld, 0.5, 64, 0.5);
        return endWorld.spawn(loc, Phantom.class);
    }

    @Test
    void unprovokedPhantomCannotAcquireATarget() {
        Phantom phantom = spawnPhantom();
        PlayerMock player = server.addPlayer();

        EntityTargetLivingEntityEvent event =
                new EntityTargetLivingEntityEvent(phantom, player, EntityTargetLivingEntityEvent.TargetReason.CLOSEST_PLAYER);
        server.getPluginManager().callEvent(event);

        assertTrue(event.isCancelled(), "An unprovoked phantom must never be allowed to acquire a target");
    }

    @Test
    void provokedPhantomCanAcquireATarget() {
        Phantom phantom = spawnPhantom();
        PlayerMock attacker = server.addPlayer();

        // Provoke the phantom the same way a real hit would. Note this must
        // be simulateDamage(), not plain damage(): LivingEntityMock#damage()
        // only mutates health directly and never fires an
        // EntityDamageByEntityEvent, so the plugin's registered listener
        // would never see the hit. simulateDamage() is MockBukkit's
        // event-firing equivalent of the real Bukkit API a sword-swing
        // ultimately invokes - rather than hand-constructing that event
        // (whose exact constructor overload set has changed across API
        // versions) directly in the test. simulateDamage() is only declared
        // on the concrete LivingEntityMock/PhantomMock, not on the Phantom
        // interface, so it needs a cast; world.spawn(loc, Phantom.class) is
        // registered to always return a PhantomMock at runtime, so this is safe.
        ((PhantomMock) phantom).simulateDamage(2.0, attacker);

        EntityTargetLivingEntityEvent targetEvent =
                new EntityTargetLivingEntityEvent(phantom, attacker, EntityTargetLivingEntityEvent.TargetReason.CLOSEST_PLAYER);
        server.getPluginManager().callEvent(targetEvent);

        assertFalse(targetEvent.isCancelled(), "A provoked phantom must be allowed to acquire a target");
    }

    @Test
    void damageFromNonPlayerDoesNotProvoke() {
        // e.g. void damage, fire, another mob - resolvePlayerAttacker()
        // must return null and the phantom must stay passive.
        Phantom phantom = spawnPhantom();
        Phantom otherPhantom = spawnPhantom();

        ((PhantomMock) phantom).simulateDamage(1.0, otherPhantom);

        PlayerMock somePlayer = server.addPlayer();
        EntityTargetLivingEntityEvent targetEvent =
                new EntityTargetLivingEntityEvent(phantom, somePlayer, EntityTargetLivingEntityEvent.TargetReason.CLOSEST_PLAYER);
        server.getPluginManager().callEvent(targetEvent);

        assertTrue(targetEvent.isCancelled(), "Damage from a non-player source must not provoke the phantom");
    }

    @Test
    void onlyTheDamagedPhantomBecomesProvokedNotOthersNearby() {
        Phantom attacked = spawnPhantom();
        Phantom bystander = spawnPhantom();
        PlayerMock attacker = server.addPlayer();

        ((PhantomMock) attacked).simulateDamage(2.0, attacker);

        EntityTargetLivingEntityEvent bystanderTarget =
                new EntityTargetLivingEntityEvent(bystander, attacker, EntityTargetLivingEntityEvent.TargetReason.CLOSEST_PLAYER);
        server.getPluginManager().callEvent(bystanderTarget);

        assertTrue(bystanderTarget.isCancelled(),
                "Attacking one phantom must not provoke a different, untouched phantom nearby");
    }

    @Test
    void provokedPhantomGetsItsAttackDamageMultiplied() {
        // Regression coverage for the "hits once and stops" complaint this
        // was built to fix: passive-until-attacked alone only ever gated
        // *whether* a phantom could target a player, never how hard it hit
        // once it did - so a provoked phantom used to deal plain vanilla
        // damage. PhantomAggressionTuner.onProvoked() is what's supposed to
        // fix that; this asserts it's actually wired in and doing its job.
        Phantom phantom = spawnPhantom();
        PlayerMock attacker = server.addPlayer();

        // MockBukkit doesn't pre-register every vanilla attribute on a fresh
        // entity mock - ATTACK_DAMAGE has to be explicitly registered before
        // getAttribute() will return anything but null. Real Paper always
        // has this attribute present on a Phantom, so this is purely a mock
        // setup step, not something PhantomAggressionTuner needs to handle.
        ((PhantomMock) phantom).registerAttribute(Attribute.ATTACK_DAMAGE);
        // A size-0 phantom keeps the generic default of 2 on Paper, but a
        // bigger one has 6 + size. Use a non-default base so the assertion
        // proves the boost scales the real base, not the generic default.
        phantom.getAttribute(Attribute.ATTACK_DAMAGE).setBaseValue(6.0);

        double expectedMultiplier = plugin.getSettings().getProvokedDamageMultiplier();

        ((PhantomMock) phantom).simulateDamage(2.0, attacker);

        double boostedValue = phantom.getAttribute(Attribute.ATTACK_DAMAGE).getValue();
        assertEquals(6.0 * expectedMultiplier, boostedValue, 0.001,
                "A provoked phantom's attack damage must be multiplied by provoked-damage-multiplier");
    }
}