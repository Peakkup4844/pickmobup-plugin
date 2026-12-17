package com.pickmobup.listener;

import com.pickmobup.carry.CarryManager;
import org.bukkit.GameMode;
import org.bukkit.entity.Entity;
import org.bukkit.entity.Player;
import org.bukkit.event.EventHandler;
import org.bukkit.event.EventPriority;
import org.bukkit.event.Listener;
import org.bukkit.event.entity.EntityTransformEvent;
import org.bukkit.event.entity.PigZapEvent;
import org.bukkit.event.entity.PlayerDeathEvent;
import org.bukkit.event.player.PlayerGameModeChangeEvent;
import org.bukkit.event.player.PlayerJoinEvent;
import org.bukkit.event.player.PlayerQuitEvent;
import org.bukkit.event.world.EntitiesLoadEvent;

import java.util.Collections;

public class CleanupListener implements Listener {

    private final CarryManager carryManager;

    public CleanupListener(CarryManager carryManager) {
        this.carryManager = carryManager;
    }

    @EventHandler
    public void onQuit(PlayerQuitEvent event) {
        carryManager.drop(event.getPlayer());
        // The quitting player may itself be carried: restore it before its data is saved.
        carryManager.releaseCarried(event.getPlayer());
    }

    // MONITOR + ignoreCancelled: Paper lets plugins cancel a death (revives), so act only on a real one.
    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    public void onDeath(PlayerDeathEvent event) {
        Player player = event.getEntity();
        carryManager.drop(player);
        // A carried player who dies is released too: with instant respawn they are valid again
        // before maintenance looks, and PACKET mode has no real mount that would break.
        carryManager.releaseCarried(player);
    }

    // Spectators pass through walls: they can't keep carrying, or stay carried.
    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    public void onGameModeChange(PlayerGameModeChangeEvent event) {
        if (event.getNewGameMode() == GameMode.SPECTATOR) {
            carryManager.drop(event.getPlayer());
            carryManager.releaseCarried(event.getPlayer());
        }
    }

    // A carried mob converting (cure, lightning, growing up, slime split...) hands its frozen
    // state to the new entity: undo that and end the carry.
    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    public void onTransform(EntityTransformEvent event) {
        carryManager.onTransform(event.getEntity(), event.getTransformedEntities());
    }

    // Before 1.21 a pig struck by lightning fires only this, not EntityTransformEvent.
    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    public void onPigZap(PigZapEvent event) {
        carryManager.onTransform(event.getEntity(), Collections.singletonList(event.getPigZombie()));
    }

    // Entities saved mid-carry (e.g. left behind in an unloading chunk in PACKET mode,
    // or a server crash) come back frozen/invulnerable: undo that when they load.
    @EventHandler(priority = EventPriority.LOWEST)
    public void onEntitiesLoad(EntitiesLoadEvent event) {
        for (Entity entity : event.getEntities()) {
            carryManager.recoverIfOrphaned(entity);
        }
    }

    @EventHandler(priority = EventPriority.LOWEST)
    public void onJoin(PlayerJoinEvent event) {
        carryManager.recoverIfOrphaned(event.getPlayer());
    }
}
