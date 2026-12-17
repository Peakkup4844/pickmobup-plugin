package com.pickmobup.mount;

import org.bukkit.entity.Entity;
import org.bukkit.entity.Player;

/**
 * Real vanilla passenger: the entity becomes a passenger of the player, so it
 * rides on the player's head and follows automatically. Works on Spigot, Paper
 * and Folia without any extra dependency.
 *
 * <p>Limitation: the carrier becomes a real vehicle, and Spigot and Paper refuse to
 * teleport a player who has passengers (Folia's teleportAsync takes them along).
 * Other plugins' teleports (/spawn, /home, /tpa...) fail while carrying in this
 * mode; PACKET mode avoids it.
 */
public class PassengerMountStrategy implements MountStrategy {

    @Override
    public MountMode mode() {
        return MountMode.PASSENGER;
    }

    @Override
    public boolean mount(Player carrier, Entity entity) {
        // Make sure the entity is not riding/being ridden by something else.
        if (entity.getVehicle() != null) {
            entity.leaveVehicle();
        }
        // A plugin may cancel the EntityMountEvent (and some 1.20.1 builds still report
        // success then), so check where the entity actually ended up.
        carrier.addPassenger(entity);
        return carrier.equals(entity.getVehicle());
    }

    @Override
    public boolean dismount(Player carrier, Entity entity) {
        // removePassenger makes the entity leave whatever it rides, so only while that's us.
        if (carrier.equals(entity.getVehicle())) {
            carrier.removePassenger(entity);
        }
        // A plugin cancelling the EntityDismountEvent leaves it riding.
        return !carrier.equals(entity.getVehicle());
    }

    @Override
    public boolean isMounted(Player carrier, Entity entity) {
        // Ejected by another plugin, dismounted by a portal trip, ...: the carry has ended.
        return carrier.equals(entity.getVehicle());
    }
}
