package com.pickmobup.listener;

import com.pickmobup.carry.CarryManager;
import org.bukkit.entity.ArmorStand;
import org.bukkit.entity.Player;
import org.bukkit.event.Event;
import org.bukkit.event.EventHandler;
import org.bukkit.event.EventPriority;
import org.bukkit.event.Listener;
import org.bukkit.event.block.Action;
import org.bukkit.event.player.PlayerInteractAtEntityEvent;
import org.bukkit.event.player.PlayerInteractEntityEvent;
import org.bukkit.event.player.PlayerInteractEvent;
import org.bukkit.event.player.PlayerQuitEvent;
import org.bukkit.inventory.EquipmentSlot;

import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;

public class InteractListener implements Listener {

    /**
     * One right-click reaches the server as several packets handled back to back: the main
     * hand, then the off hand, then item use. Once we take the click as a pickup, the rest of
     * it is dropped for this long, so e.g. an off-hand water bucket doesn't scoop up the mob
     * we just lifted and an ender pearl in hand isn't thrown as well.
     */
    private static final long CLICK_REMAINDER_NANOS = TimeUnit.MILLISECONDS.toNanos(250);

    private final CarryManager carryManager;
    /** player -> System.nanoTime() until which the rest of a click we consumed is dropped */
    private final Map<UUID, Long> consumedClicks = new ConcurrentHashMap<>();

    public InteractListener(CarryManager carryManager) {
        this.carryManager = carryManager;
    }

    // LOWEST so nothing acts on a carried entity first: it must not be bucketed, leashed, fed,
    // ridden or traded with (vanilla would e.g. save its frozen AI/invulnerability into the bucket).
    @EventHandler(priority = EventPriority.LOWEST)
    public void onInteractEntityEarly(PlayerInteractEntityEvent event) {
        if (guard(event)) {
            explainCarried(event); // every click on a mob sends this one
        }
    }

    @EventHandler(priority = EventPriority.LOWEST)
    public void onInteractAtEntityEarly(PlayerInteractAtEntityEvent event) {
        if (guard(event) && event.getRightClicked() instanceof ArmorStand) {
            explainCarried(event); // armor stands only ever get this one
        }
    }

    /** Cancels the rest of a consumed click and any click on a carried entity; true for the latter. */
    private boolean guard(PlayerInteractEntityEvent event) {
        if (event.getHand() == EquipmentSlot.OFF_HAND && inConsumedClick(event.getPlayer())) {
            event.setCancelled(true);
            return false;
        }
        if (!carryManager.isClaimed(event.getRightClicked())) {
            return false;
        }
        event.setCancelled(true);
        return true;
    }

    /** A sneak-click on a carried entity: tell the player why nothing happens, as before. */
    private void explainCarried(PlayerInteractEntityEvent event) {
        Player player = event.getPlayer();
        // attemptPickup fails on the claim; it only sends "already carrying" / "already carried".
        if (event.getHand() == EquipmentSlot.HAND && player.isSneaking()
                && carryManager.attemptPickup(player, event.getRightClicked())) {
            markConsumed(player);
        }
    }

    // HIGH so protection plugins get to cancel the click before we act on it.
    @EventHandler(priority = EventPriority.HIGH, ignoreCancelled = true)
    public void onInteractEntity(PlayerInteractEntityEvent event) {
        tryPickup(event);
    }

    // Armor stands take the click client-side at INTERACT_AT, so the plain interact never comes for them.
    @EventHandler(priority = EventPriority.HIGH, ignoreCancelled = true)
    public void onInteractAtEntity(PlayerInteractAtEntityEvent event) {
        if (event.getRightClicked() instanceof ArmorStand) {
            tryPickup(event);
        }
    }

    private void tryPickup(PlayerInteractEntityEvent event) {
        if (event.getHand() != EquipmentSlot.HAND) {
            return; // avoid firing twice (off-hand)
        }
        Player player = event.getPlayer();
        if (!player.isSneaking()) {
            return;
        }
        if (carryManager.attemptPickup(player, event.getRightClicked())) {
            event.setCancelled(true);
            markConsumed(player);
        }
    }

    // Item use that trails a consumed click (a pearl in the main hand, a bucket in the off hand...).
    @EventHandler(priority = EventPriority.LOWEST)
    public void onInteract(PlayerInteractEvent event) {
        Action action = event.getAction();
        if ((action == Action.RIGHT_CLICK_AIR || action == Action.RIGHT_CLICK_BLOCK)
                && inConsumedClick(event.getPlayer())) {
            event.setUseInteractedBlock(Event.Result.DENY);
            event.setUseItemInHand(Event.Result.DENY);
        }
    }

    @EventHandler
    public void onQuit(PlayerQuitEvent event) {
        consumedClicks.remove(event.getPlayer().getUniqueId());
    }

    private void markConsumed(Player player) {
        consumedClicks.put(player.getUniqueId(), System.nanoTime() + CLICK_REMAINDER_NANOS);
    }

    private boolean inConsumedClick(Player player) {
        Long until = consumedClicks.get(player.getUniqueId());
        if (until == null) {
            return false;
        }
        if (System.nanoTime() - until < 0) {
            return true;
        }
        consumedClicks.remove(player.getUniqueId(), until);
        return false;
    }
}
