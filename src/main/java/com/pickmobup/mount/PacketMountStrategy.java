package com.pickmobup.mount;

import com.github.retrooper.packetevents.PacketEvents;
import com.github.retrooper.packetevents.wrapper.play.server.WrapperPlayServerSetPassengers;
import org.bukkit.Location;
import org.bukkit.entity.Entity;
import org.bukkit.entity.Player;

import java.util.List;
import java.util.UUID;
import java.util.function.Predicate;

/**
 * Visual-only mount driven by PacketEvents. The entity is NOT a real server-side
 * passenger; instead a "set passengers" packet is sent to nearby clients so they
 * render the entity riding the carrier. The real entity is kept following the
 * carrier by {@code CarryManager} (see {@link #needsFollow()}).
 *
 * This class only loads when PacketEvents is present, so its imports are safe.
 */
public class PacketMountStrategy implements MountStrategy {

    /** Whether an entity can be inspected from the current thread (Folia: owned by this region). */
    private final Predicate<Entity> ownedHere;

    public PacketMountStrategy(Predicate<Entity> ownedHere) {
        this.ownedHere = ownedHere;
    }

    @Override
    public MountMode mode() {
        return MountMode.PACKET;
    }

    @Override
    public boolean mount(Player carrier, Entity entity) {
        broadcast(carrier, entity);
        return true;
    }

    @Override
    public boolean dismount(Player carrier, Entity entity) {
        broadcast(carrier, null);
        return true;
    }

    @Override
    public void maintain(Player carrier, Entity entity) {
        // Re-send so players who came into view also see the mount.
        broadcast(carrier, entity);
    }

    @Override
    public boolean needsFollow() {
        return true;
    }

    @Override
    public boolean isMounted(Player carrier, Entity entity) {
        // Nothing real links the two, but if something now rides the entity or carries it
        // (a player mounting a saddled mob, another plugin), follow teleports start failing
        // while clients keep drawing it on the carrier's head.
        return entity.getVehicle() == null && entity.getPassengers().isEmpty();
    }

    /**
     * The packet replaces the carrier's whole passenger list on the client, so it lists
     * the carrier's real passengers (e.g. another plugin's name tag entity) as well.
     */
    private void broadcast(Player carrier, Entity carried) {
        List<Entity> real = carrier.getPassengers();
        int[] passengers = new int[real.size() + (carried != null ? 1 : 0)];
        int i = 0;
        for (Entity passenger : real) {
            passengers[i++] = passenger.getEntityId();
        }
        if (carried != null) {
            passengers[i] = carried.getEntityId();
        }
        WrapperPlayServerSetPassengers packet =
                new WrapperPlayServerSetPassengers(carrier.getEntityId(), passengers);
        // Only clients that may be tracking the carrier: nobody tracks an entity beyond view
        // distance, and the rest would log "Received passengers for unknown entity". A player in
        // another Folia region is that far away too, and can't be inspected from here.
        Location at = carrier.getLocation();
        double range = carrier.getWorld().getViewDistance() * 16.0;
        UUID carrierId = carrier.getUniqueId();
        for (Player viewer : carrier.getWorld().getPlayers()) {
            boolean send = viewer.getUniqueId().equals(carrierId)
                    || (ownedHere.test(viewer) && viewer.canSee(carrier)
                    && horizontalDistanceSquared(viewer.getLocation(), at) <= range * range);
            if (send) {
                PacketEvents.getAPI().getPlayerManager().sendPacket(viewer, packet);
            }
        }
    }

    private static double horizontalDistanceSquared(Location a, Location b) {
        double dx = a.getX() - b.getX();
        double dz = a.getZ() - b.getZ();
        return dx * dx + dz * dz;
    }
}
