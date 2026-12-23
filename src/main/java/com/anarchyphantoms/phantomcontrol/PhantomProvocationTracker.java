package com.anarchyphantoms.phantomcontrol;

import org.bukkit.NamespacedKey;
import org.bukkit.entity.Phantom;
import org.bukkit.persistence.PersistentDataContainer;
import org.bukkit.persistence.PersistentDataType;

import java.util.UUID;

/**
 * Tracks, per individual phantom entity, whether it has been provoked
 * (attacked by a player). Provoked state is stored directly on the entity
 * via PersistentDataContainer so it survives chunk unload/reload without
 * needing an in-memory map (and without leaking memory).
 */
public final class PhantomProvocationTracker {

    private final NamespacedKey provokedKey;
    private final NamespacedKey provokedAtKey;
    private final NamespacedKey lastAttackerKey;

    public PhantomProvocationTracker(AnarchyPhantomsPlugin plugin) {
        this.provokedKey = new NamespacedKey(plugin, "provoked");
        this.provokedAtKey = new NamespacedKey(plugin, "provoked_at_tick");
        this.lastAttackerKey = new NamespacedKey(plugin, "last_attacker");
    }

    /**
     * Marks the phantom as provoked (hostile + vocal) as of the given world
     * tick ({@code World#getGameTime()}, which only ever counts up).
     *
     * @return true if this call transitioned the phantom from not-provoked to
     *         provoked (i.e. this is a genuinely new provocation, not a
     *         repeat hit on an already-hostile phantom). Callers use this to
     *         decide whether a passive-to-aggressive debug/notification
     *         event should fire.
     */
    public boolean markProvoked(Phantom phantom, long currentTick) {
        boolean wasProvoked = isProvoked(phantom);
        PersistentDataContainer data = phantom.getPersistentDataContainer();
        data.set(provokedKey, PersistentDataType.BYTE, (byte) 1);
        data.set(provokedAtKey, PersistentDataType.LONG, currentTick);
        return !wasProvoked;
    }

    public void clearProvoked(Phantom phantom) {
        PersistentDataContainer data = phantom.getPersistentDataContainer();
        data.remove(provokedKey);
        data.remove(provokedAtKey);
        data.remove(lastAttackerKey);
    }

    /**
     * Records the player who most recently hit this phantom: the one it
     * goes after. Stored on the entity (not in memory) so a phantom that is
     * unloaded and reloaded mid-provocation still knows who it's angry at.
     */
    public void setLastAttacker(Phantom phantom, UUID attackerId) {
        phantom.getPersistentDataContainer().set(lastAttackerKey, PersistentDataType.STRING, attackerId.toString());
    }

    /** The player who most recently hit this phantom, or null if unknown. */
    public UUID getLastAttacker(Phantom phantom) {
        String value = phantom.getPersistentDataContainer().get(lastAttackerKey, PersistentDataType.STRING);
        if (value == null) {
            return null;
        }
        try {
            return UUID.fromString(value);
        } catch (IllegalArgumentException e) {
            return null;
        }
    }

    /**
     * Whether the phantom is provoked right now: flagged, and (for a finite
     * window) provoked no more than durationTicks ago. Unlike
     * {@link #isProvoked}, a flag left behind after the window lapsed
     * (e.g. the phantom was unloaded before its expiry task ran) does not
     * count, and neither does one stamped in the future: game time never runs
     * backwards, so that can only be a phantom saved by an older build that
     * stamped the day/night clock instead.
     *
     * @param durationTicks the provocation window; negative means permanent
     */
    public boolean isCurrentlyProvoked(Phantom phantom, long nowTick, long durationTicks) {
        if (!isProvoked(phantom)) {
            return false;
        }
        if (durationTicks < 0) {
            return true;
        }
        long provokedAt = getProvokedAtTick(phantom);
        if (provokedAt < 0) {
            return false;
        }
        long elapsed = nowTick - provokedAt;
        return elapsed >= 0 && elapsed <= durationTicks;
    }

    public boolean isProvoked(Phantom phantom) {
        PersistentDataContainer data = phantom.getPersistentDataContainer();
        Byte value = data.get(provokedKey, PersistentDataType.BYTE);
        return value != null && value == (byte) 1;
    }

    /**
     * Returns the world tick the phantom was provoked at, or -1 if it has never been provoked.
     */
    public long getProvokedAtTick(Phantom phantom) {
        PersistentDataContainer data = phantom.getPersistentDataContainer();
        Long value = data.get(provokedAtKey, PersistentDataType.LONG);
        return value != null ? value : -1L;
    }
}