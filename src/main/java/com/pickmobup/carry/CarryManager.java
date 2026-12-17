package com.pickmobup.carry;

import com.pickmobup.PickMobUpPlugin;
import com.pickmobup.config.PluginConfig;
import com.pickmobup.message.MessageService;
import com.pickmobup.mount.MountMode;
import com.pickmobup.mount.MountStrategy;
import com.pickmobup.mount.PacketMountStrategy;
import com.pickmobup.mount.PassengerMountStrategy;
import com.pickmobup.util.EntityUtil;
import com.tcoded.folialib.impl.PlatformScheduler;
import com.tcoded.folialib.wrapper.task.WrappedTask;
import org.bukkit.GameMode;
import org.bukkit.Location;
import org.bukkit.NamespacedKey;
import org.bukkit.entity.Entity;
import org.bukkit.entity.HumanEntity;
import org.bukkit.entity.LivingEntity;
import org.bukkit.entity.Player;
import org.bukkit.entity.Villager;
import org.bukkit.persistence.PersistentDataContainer;
import org.bukkit.persistence.PersistentDataType;
import org.bukkit.potion.PotionEffect;
import org.bukkit.potion.PotionEffectType;
import org.bukkit.util.Vector;

import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.logging.Level;

public class CarryManager {

    private final PickMobUpPlugin plugin;
    private final PlatformScheduler scheduler;
    private final MessageService messages;

    /** carrier UUID -> session */
    private final Map<UUID, CarrySession> sessions = new ConcurrentHashMap<>();
    /** entity UUIDs currently claimed, so the same entity can't be grabbed twice (also covers PACKET mode). */
    private final Set<UUID> claimed = ConcurrentHashMap.newKeySet();
    /** thrown entity UUID -> the task that strips our Slow Falling once it lands. */
    private final Map<UUID, WrappedTask> landingTasks = new ConcurrentHashMap<>();

    private final PassengerMountStrategy passengerStrategy = new PassengerMountStrategy();
    private MountStrategy packetStrategy; // lazily created only if PacketEvents present
    private boolean warnedPacketMissing;
    private boolean packetUnusable; // a "PacketEvents" plugin without the API we were built against

    /**
     * The entity's pre-carry AI/invulnerability, persisted on the entity itself so an
     * entity saved mid-carry (left in an unloading chunk or a crash in PACKET mode, a
     * carried player quitting) is repaired the next time it loads instead of staying
     * frozen and invulnerable. A mob carried in PASSENGER mode is not saved at all while
     * it rides a player (vanilla skips passengers and players don't store theirs), so a
     * crash mid-carry loses it; a normal shutdown puts everything down first.
     */
    private final NamespacedKey prevAiKey;
    private final NamespacedKey prevInvulnKey;

    public CarryManager(PickMobUpPlugin plugin) {
        this.plugin = plugin;
        this.prevAiKey = new NamespacedKey(plugin, "prev-ai");
        this.prevInvulnKey = new NamespacedKey(plugin, "prev-invulnerable");
        this.scheduler = plugin.getFoliaLib().getScheduler();
        this.messages = plugin.messages();
    }

    public boolean isCarrying(UUID id) {
        return sessions.containsKey(id);
    }

    /** Whether the entity is currently being carried by someone. */
    public boolean isClaimed(Entity entity) {
        return claimed.contains(entity.getUniqueId());
    }

    private PluginConfig cfg() {
        return plugin.config();
    }

    private long msToTicks(long ms) {
        return Math.max(1L, ms / 50L);
    }

    private void debug(String message) {
        if (cfg().debug()) {
            plugin.getLogger().info("[debug] " + message);
        }
    }

    // ---- pickup ----------------------------------------------------------

    /**
     * Try to pick up the target. Returns true if the interaction should be
     * cancelled. We only cancel (and message) once we are confident the player
     * intends a pickup; otherwise we stay silent so normal interactions
     * (villager trading, etc.) are never broken.
     */
    public boolean attemptPickup(Player player, Entity target) {
        if (!(target instanceof LivingEntity) || target.equals(player)) {
            return false;
        }

        PluginConfig cfg = cfg();

        // Silent rejections: not our concern -> let vanilla handle the click.
        if (player.getGameMode() == GameMode.SPECTATOR) {
            return false; // they pass through walls: no carrying mobs out of pens or into the void
        }
        if (claimed.contains(player.getUniqueId())) {
            return false; // being carried (PACKET mode leaves a carried player free to click)
        }
        if (!player.hasPermission("pickmobup.use")) {
            return false;
        }
        if (!cfg.isWorldAllowed(player.getWorld().getName())) {
            return false;
        }
        if (target instanceof Player
                && (!cfg.allowCarryPlayers() || !player.hasPermission("pickmobup.carryplayers"))) {
            return false;
        }
        if (!cfg.isTypeAllowed(target.getType())) {
            return false;
        }

        // From here we treat the click as a deliberate pickup attempt.
        if (isCarrying(player.getUniqueId())) {
            messages.feedback(player, "already-carrying");
            return true;
        }
        if (claimed.contains(target.getUniqueId())) {
            messages.feedback(player, "entity-already-carried");
            return true;
        }
        // Riding / ridden by something, or itself carrying (PACKET mode leaves no real passenger to see).
        if (!target.getPassengers().isEmpty() || target.getVehicle() != null
                || isCarrying(target.getUniqueId())) {
            messages.feedback(player, "entity-busy");
            return true;
        }
        // Atomic claim guards against duplicate/concurrent pickups (incl. PACKET mode).
        if (!claimed.add(target.getUniqueId())) {
            messages.feedback(player, "entity-already-carried");
            return true;
        }

        CarrySession session = new CarrySession(player.getUniqueId(), target);
        session.ignoreNextSneakRelease = true;
        boolean mounted = false;
        try {
            session.strategy = resolveStrategy();

            // Undo a stale mark first so we don't record the frozen state as the "previous" one.
            recoverIfOrphaned(target);
            wakeUp((LivingEntity) target);
            session.width = target.getWidth(); // after waking: a sleeping mob measures 0.2 x 0.2
            session.height = target.getHeight();
            PersistentDataContainer pdc = target.getPersistentDataContainer();
            if (cfg.disableAi() && !(target instanceof Player)) {
                LivingEntity le = (LivingEntity) target;
                session.aiChanged = true;
                session.prevAi = le.hasAI();
                pdc.set(prevAiKey, PersistentDataType.BYTE, (byte) (session.prevAi ? 1 : 0));
                le.setAI(false);
            }
            // isInvulnerable() also reports immunity that passes (a player whose client is still
            // loading after join/respawn, a Warden digging or emerging), while setInvulnerable writes
            // the flag that is saved: only ever add our own flag and take it off again, never write
            // true back. Something already invulnerable needs nothing from us.
            if (cfg.invulnerable() && !target.isInvulnerable()) {
                session.invulnChanged = true;
                session.prevInvuln = false;
                pdc.set(prevInvulnKey, PersistentDataType.BYTE, (byte) 0);
                target.setInvulnerable(true);
            }

            mounted = session.strategy.mount(player, target);
            if (!mounted) {
                debug("Mount of " + target.getType() + " on " + player.getName()
                        + " was refused (EntityMountEvent cancelled by another plugin?)");
            }
        } catch (Throwable t) {
            plugin.getLogger().log(Level.WARNING, "อุ้มไม่สำเร็จ: " + target.getType(), t);
        }

        if (!mounted) {
            // Undo everything above: the claim, the frozen state and any partial mount.
            if (session.strategy != null) {
                try {
                    session.strategy.dismount(player, target);
                } catch (Throwable ignored) {
                }
            }
            restoreState(session);
            claimed.remove(target.getUniqueId());
            messages.feedback(player, "cannot-carry-entity");
            return true;
        }

        sessions.put(player.getUniqueId(), session);
        startMaintenance(player, session);

        messages.feedback(player, "pickup-success", "%entity%", EntityUtil.displayName(target));
        cfg.playSound(player, "pickup");
        return true;
    }

    /**
     * A sleeping villager or player keeps its bed (and a villager is put back beside it when it
     * wakes up) unless woken first: riding only changes the pose.
     */
    private static void wakeUp(LivingEntity target) {
        if (!target.isSleeping()) {
            return;
        }
        if (target instanceof Villager) {
            ((Villager) target).wakeup();
        } else if (target instanceof HumanEntity) {
            ((HumanEntity) target).wakeup(false);
        }
    }

    private MountStrategy resolveStrategy() {
        if (cfg().mountMode() != MountMode.PACKET) {
            return passengerStrategy;
        }
        if (!plugin.isPacketEventsAvailable()) {
            if (!warnedPacketMissing) {
                warnedPacketMissing = true;
                plugin.getLogger().warning("mount-mode=PACKET แต่ไม่พบปลั๊กอิน PacketEvents - fallback เป็น PASSENGER");
            }
            return passengerStrategy;
        }
        if (packetStrategy == null && !packetUnusable) {
            try {
                packetStrategy = new PacketMountStrategy(scheduler::isOwnedByCurrentRegion);
            } catch (LinkageError incompatible) {
                packetUnusable = true;
                plugin.getLogger().log(Level.WARNING,
                        "PacketEvents ที่ติดตั้งไว้ใช้กับปลั๊กอินนี้ไม่ได้ - fallback เป็น PASSENGER", incompatible);
            }
        }
        return packetStrategy != null ? packetStrategy : passengerStrategy;
    }

    // ---- sneak handling --------------------------------------------------

    public void onSneakPress(Player player) {
        CarrySession s = sessions.get(player.getUniqueId());
        // A repeated press without a release (e.g. a modified client) must not schedule a second charge.
        if (s == null || s.charging || s.pendingChargeTask != null) {
            return;
        }
        // Schedule entering charge mode once the tap-threshold elapses.
        // Use the Runnable overload so we get a cancellable WrappedTask back.
        long delay = msToTicks(cfg().tapThresholdMs());
        s.pendingChargeTask = scheduler.runAtEntityLater(player, () -> {
            s.pendingChargeTask = null;
            if (sessions.get(player.getUniqueId()) != s) {
                return;
            }
            if (!player.isOnline() || !player.isSneaking()) {
                return;
            }
            beginCharge(player, s);
        }, delay);
    }

    public void onSneakRelease(Player player) {
        CarrySession s = sessions.get(player.getUniqueId());
        if (s == null) {
            return;
        }
        if (s.ignoreNextSneakRelease) {
            s.ignoreNextSneakRelease = false;
            return;
        }
        if (s.charging) {
            throwEntity(player, s);
            return;
        }
        // Released before threshold -> tap -> place.
        if (s.pendingChargeTask != null) {
            s.pendingChargeTask.cancel();
            s.pendingChargeTask = null;
        }
        place(player, s);
    }

    private void beginCharge(Player player, CarrySession s) {
        s.charging = true;
        s.chargeStartNanos = System.nanoTime();
        if (!cfg().throwEnabled()) {
            return; // no meter; the release places the entity with the "throw-disabled" notice.
        }
        long period = cfg().chargeUpdateTicks();
        s.chargeTask = scheduler.runAtEntityTimer(player, () -> {
            if (sessions.get(player.getUniqueId()) != s || !s.charging || !player.isOnline()) {
                if (s.chargeTask != null) {
                    s.chargeTask.cancel();
                }
                return;
            }
            double frac = chargeFraction(s);
            messages.charge(player, frac, (int) Math.round(frac * 100));
        }, 1L, period); // Folia rejects an initial delay below one tick
    }

    private double chargeFraction(CarrySession s) {
        // Monotonic clock: a wall-clock step back mid-charge must not give a negative (reversed) throw.
        long elapsed = Math.max(0L, (System.nanoTime() - s.chargeStartNanos) / 1_000_000L);
        long cycleMs = (long) cfg().chargeCycleTicks() * 50L;
        if (cycleMs <= 0) {
            return 1.0;
        }
        double phase = (elapsed % cycleMs) / (double) cycleMs; // 0..1
        // Triangle wave: 0 -> 1 -> 0
        return phase < 0.5 ? phase * 2.0 : (1.0 - phase) * 2.0;
    }

    // ---- place / throw ---------------------------------------------------

    public void place(Player player, CarrySession s) {
        place(player, s, "place-success");
    }

    private void place(Player player, CarrySession s, String messageKey) {
        Entity e = s.entity;
        boolean present = isPresent(e);
        Location feet = player.getLocation();
        Location loc = present ? EntityUtil.clearSpot(feet, feet, s.width, s.height) : null;
        if (present && loc == null) {
            keepCarrying(player, s, "no-space"); // forcing it in would put it inside a block
            return;
        }
        if (!detachForRelease(player, s)) {
            return;
        }
        endSession(player, s);
        if (!present) {
            restoreState(s);
            return; // it died or despawned on our head before maintenance noticed: nothing to put down
        }

        // Put down in mid-air (holding on to a ladder, flying, on scaffolding): it falls, so
        // protect it like a throw. Player re-declares isOnGround deprecated (the client reports
        // it), which is good enough for this.
        boolean falls = cfg().slowFalling() && !((Entity) player).isOnGround();
        moveThenRestore(s, loc, falls ? () -> applyThrow(e, null, true) : null);

        messages.feedback(player, messageKey);
        cfg().playSound(player, "place");
    }

    public void throwEntity(Player player, CarrySession s) {
        if (!cfg().throwEnabled()) {
            place(player, s, "throw-disabled");
            return;
        }

        double frac = chargeFraction(s);
        Entity e = s.entity;
        boolean present = isPresent(e);
        // From the carrier's eyes, or lower / aside where the mob doesn't start inside a block:
        // collision ignores a block the hitbox already overlaps, so a mob launched half inside a
        // wall flies straight through it. No such spot: it doesn't fit here, keep it.
        final Location launch = present
                ? EntityUtil.clearSpot(player.getEyeLocation(), player.getLocation(), s.width, s.height)
                : null;
        if (present && launch == null) {
            keepCarrying(player, s, "no-space");
            return;
        }
        if (!detachForRelease(player, s)) {
            return;
        }
        endSession(player, s);
        if (!present) {
            restoreState(s);
            return; // it died or despawned on our head before maintenance noticed: nothing to throw
        }

        double power = frac * cfg().maxPowerBlocks();
        Vector dir = player.getEyeLocation().getDirection().normalize();
        final Vector velocity = dir.multiply(power * cfg().velocityPerBlock());
        velocity.setY(velocity.getY() + cfg().upwardBoost());

        final boolean applySlow = cfg().slowFalling();
        // Launch from the carrier's position (matters for PACKET mode where the real entity
        // lags behind). teleportAsync finishes a tick later and wipes velocity, so the throw
        // must be applied AFTER the teleport completes -- otherwise the entity just drops off
        // the player's head with no momentum.
        moveThenRestore(s, launch, () -> applyThrow(e, velocity, applySlow));

        messages.feedback(player, "throw-success", "%power%", String.format(Locale.ROOT, "%.1f", power));
        cfg().playSound(player, "throw");
    }

    /**
     * Dismount for a place/throw. Returns false, leaving the carry in place, if the entity is
     * still on our head because another plugin cancelled the dismount.
     */
    private boolean detachForRelease(Player player, CarrySession s) {
        boolean detached;
        try {
            detached = s.strategy.dismount(player, s.entity);
        } catch (Throwable t) {
            detached = true; // can't tell: release as before
        }
        if (detached) {
            return true;
        }
        keepCarrying(player, s, "place-blocked");
        return false;
    }

    /** The release can't happen now: keep carrying; the next tap / hold starts over. */
    private void keepCarrying(Player player, CarrySession s, String messageKey) {
        boolean meterShown = s.charging && cfg().throwEnabled();
        s.charging = false;
        if (s.chargeTask != null) {
            s.chargeTask.cancel();
            s.chargeTask = null;
        }
        if (s.pendingChargeTask != null) {
            s.pendingChargeTask.cancel();
            s.pendingChargeTask = null;
        }
        messages.clearCharge(player, meterShown);
        messages.feedback(player, messageKey);
    }

    /**
     * Move a released entity to {@code spot}, and only then give it back its AI and vulnerability.
     * Dismounting leaves it at head height, which can be inside a ceiling or a wall until the
     * teleport a tick later: restoring first let it suffocate there.
     */
    private void moveThenRestore(CarrySession s, Location spot, Runnable then) {
        Entity e = s.entity;
        try {
            scheduler.runAtEntity(e, task -> {
                // Skip if someone picked it up again before this ran: teleporting would knock it off
                // them, and the new carry owns its state now.
                if (!e.isValid() || claimed.contains(e.getUniqueId())) {
                    return;
                }
                EntityUtil.teleport(e, spot).whenComplete((ok, ex) -> {
                    if (claimed.contains(e.getUniqueId())) {
                        return;
                    }
                    restoreState(s);
                    if (then != null) {
                        then.run();
                    }
                });
            });
        } catch (Throwable disabling) {
            restoreState(s);
        }
    }

    /** Apply the throw velocity (none for a mid-air place) and slow falling on the entity's region thread. */
    private void applyThrow(Entity e, Vector velocity, boolean applySlow) {
        scheduler.runAtEntity(e, task -> {
            if (!e.isValid() || claimed.contains(e.getUniqueId())) {
                return;
            }
            if (velocity != null) {
                e.setVelocity(velocity);
            }
            if (applySlow && e instanceof LivingEntity) {
                applySlowFalling((LivingEntity) e);
            }
        });
    }

    private void applySlowFalling(LivingEntity le) {
        WrappedTask previous = landingTasks.remove(le.getUniqueId());
        if (previous != null) {
            // Still wearing our effect from an earlier throw: start over, or that throw's
            // landing check / time limit strips it in the middle of this flight.
            previous.cancel();
            le.removePotionEffect(PotionEffectType.SLOW_FALLING);
        } else if (le.hasPotionEffect(PotionEffectType.SLOW_FALLING)) {
            return; // e.g. from a potion: leave it alone, the landing check would strip it
        }
        int maxTicks = cfg().slowFallingMaxTicks();
        le.addPotionEffect(new PotionEffect(
                PotionEffectType.SLOW_FALLING, maxTicks, 0, false, false, false));
        scheduleLandingRemoval(le, maxTicks);
    }

    private void scheduleLandingRemoval(LivingEntity entity, int maxTicks) {
        final UUID id = entity.getUniqueId();
        final int grace = cfg().slowFallingGroundGraceTicks();
        final long period = 5L;
        final long[] elapsed = {0L};
        final WrappedTask[] ref = new WrappedTask[1];
        ref[0] = scheduler.runAtEntityTimer(entity, () -> {
            elapsed[0] += period;
            // Water ends the fall too: a mob floating there never touches the ground.
            boolean landed = entity.isValid() && elapsed[0] >= grace
                    && (entity.isOnGround() || entity.isInWater());
            boolean timedOut = elapsed[0] >= maxTicks;
            if (!entity.isValid() || landed || timedOut) {
                if (entity.isValid()) {
                    entity.removePotionEffect(PotionEffectType.SLOW_FALLING);
                }
                if (ref[0] != null) {
                    ref[0].cancel();
                    landingTasks.remove(id, ref[0]);
                }
            }
        }, () -> landingTasks.remove(id, ref[0]), period, period); // Folia: entity removed
        landingTasks.put(id, ref[0]);
    }

    // ---- maintenance & cleanup ------------------------------------------

    private void startMaintenance(Player player, CarrySession s) {
        final long period = 20L; // 1 second
        s.maintenanceTask = scheduler.runAtEntityTimer(player, () -> {
            CarrySession current = sessions.get(player.getUniqueId());
            if (current != s) {
                if (s.maintenanceTask != null) {
                    s.maintenanceTask.cancel();
                }
                return;
            }
            Entity e = s.entity;
            // Folia: an entity owned by another region can't be inspected from here (it throws and
            // logs an error). A real passenger always shares our region, so one owned elsewhere has
            // come off; PACKET mode's real entity may just lag behind until the follow below.
            boolean local = e != null && scheduler.isOwnedByCurrentRegion(e);
            // Detect a carry broken externally (the passenger was ejected or the carrier changed
            // world, the entity died, or something else now rides or carries it) so we restore the
            // entity's AI/invulnerability and release the claim instead of orphaning it.
            boolean attached;
            try {
                attached = player.isOnline() && e != null && !e.isDead() && e.isValid()
                        && (local ? s.strategy.isMounted(player, e) : s.strategy.needsFollow());
            } catch (Throwable t) {
                attached = false;
            }
            if (!attached) {
                debug("Carry of " + (e != null ? e.getType() : "?") + " by " + player.getName()
                        + " broke externally; releasing it");
                abort(player, s);
                return;
            }
            if (local) {
                try {
                    s.strategy.maintain(player, e);
                } catch (Throwable ignored) {
                }
            }
            if (s.strategy.needsFollow()) {
                Location feet = player.getLocation();
                Location follow = clearSpot(s, feet, feet);
                scheduler.runAtEntity(e, task -> {
                    // A follow queued just before the carry ended must not drag the entity back.
                    if (e.isValid() && sessions.get(s.carrierId) == s) {
                        EntityUtil.teleport(e, follow);
                    }
                });
            }
        }, period, period);
    }

    /** Carried entity became invalid / carrier left while maintenance was running. */
    private void abort(Player player, CarrySession s) {
        endSession(player, s);
        detachOnCarrierThread(player, s);
        restoreState(s);
    }

    /**
     * Detach on the carrier's thread: a release from the carried entity's side (a carried
     * player quitting, a conversion) runs on the entity's thread, which on Folia may not own
     * the carrier.
     */
    private void detachOnCarrierThread(Player carrier, CarrySession s) {
        Entity e = s.entity;
        if (e == null || carrier == null || !carrier.isOnline()) {
            return;
        }
        Runnable detach = () -> {
            try {
                // A real passenger shares our region, so one owned elsewhere has already come off
                // (and can't be inspected from here); PACKET mode's packet never touches the entity.
                if (e.isValid() && (scheduler.isOwnedByCurrentRegion(e) || s.strategy.needsFollow())) {
                    s.strategy.dismount(carrier, e);
                }
            } catch (Throwable ignored) {
            }
        };
        if (scheduler.isOwnedByCurrentRegion(carrier)) {
            detach.run();
            return;
        }
        try {
            scheduler.runAtEntity(carrier, task -> detach.run());
        } catch (Throwable ignored) {
            // Carrier gone: nothing left to detach from.
        }
    }

    /** Player quit / died / became a spectator while carrying: drop the entity where they are. */
    public void drop(Player player) {
        // Boss bars are tracked per player even when nothing is carried.
        messages.clear(player);
        CarrySession s = sessions.get(player.getUniqueId());
        if (s == null) {
            return;
        }
        Entity e = s.entity;
        endSession(player, s);
        try {
            s.strategy.dismount(player, e);
        } catch (Throwable ignored) {
        }
        if (!isPresent(e)) {
            restoreState(s);
            return;
        }
        Location feet = player.getLocation();
        moveThenRestore(s, clearSpot(s, feet, feet), null);
    }

    /**
     * A carried entity is leaving the world or can't stay carried (e.g. a carried player
     * quit, died or became a spectator): release it now, before its AI/invulnerability
     * are saved to disk.
     */
    public void releaseCarried(Entity entity) {
        if (!claimed.contains(entity.getUniqueId())) {
            return;
        }
        CarrySession s = findSession(entity);
        if (s != null) {
            abort(plugin.getServer().getPlayer(s.carrierId), s);
        }
    }

    /**
     * A carried entity is being replaced (zombie villager cured, struck by lightning, tadpole
     * grown up, slime split...). Vanilla copies its carried NoAI/Invulnerable flags onto the
     * replacement but not our pre-carry marks, so end the carry and give the replacements the
     * entity's pre-carry state. Called on the entity's thread, before the replacements spawn.
     */
    public void onTransform(Entity original, List<Entity> replacements) {
        if (!claimed.contains(original.getUniqueId())) {
            return;
        }
        CarrySession s = findSession(original);
        if (s == null) {
            return;
        }
        boolean aiChanged = s.aiChanged;
        boolean prevAi = s.prevAi;
        boolean invulnChanged = s.invulnChanged;
        boolean prevInvuln = s.prevInvuln;
        Player carrier = plugin.getServer().getPlayer(s.carrierId);
        debug(original.getType() + " carried by " + (carrier != null ? carrier.getName() : s.carrierId)
                + " transformed; releasing it");
        // Dismounting the original first also stops 1.20.x from seating the replacement on the carrier.
        abort(carrier, s);
        for (Entity r : replacements) {
            if (r == null) {
                continue;
            }
            if (aiChanged && r instanceof LivingEntity) {
                ((LivingEntity) r).setAI(prevAi);
            }
            if (invulnChanged) {
                r.setInvulnerable(prevInvuln);
            }
            PersistentDataContainer pdc = r.getPersistentDataContainer();
            pdc.remove(prevAiKey);
            pdc.remove(prevInvulnKey);
            // Newer versions seat the replacement on the original's vehicle before firing the event.
            if (carrier != null && carrier.equals(r.getVehicle())) {
                r.leaveVehicle();
            }
        }
    }

    private CarrySession findSession(Entity entity) {
        UUID id = entity.getUniqueId();
        for (CarrySession s : sessions.values()) {
            if (s.entity != null && s.entity.getUniqueId().equals(id)) {
                return s;
            }
        }
        return null;
    }

    /** Plugin disable: best-effort synchronous cleanup of everything. */
    public void dropAll() {
        for (CarrySession s : sessions.values()) {
            cancelTasks(s);
            if (s.entity != null) {
                claimed.remove(s.entity.getUniqueId());
            }
            Player carrier = plugin.getServer().getPlayer(s.carrierId);
            try {
                if (carrier != null && s.entity != null) {
                    s.strategy.dismount(carrier, s.entity);
                }
            } catch (Throwable ignored) {
            }
            // No scheduling while disabling: restore directly (whatever fails here is
            // repaired from the pre-carry marks when the entity next loads).
            if (s.entity != null) {
                applyRestoreQuietly(s, s.entity);
            }
        }
        sessions.clear();
        claimed.clear();
        for (WrappedTask task : landingTasks.values()) {
            task.cancel();
        }
        landingTasks.clear();
        messages.clearAll();
    }

    /** Remove the session, cancel its tasks and release the entity claim. */
    private void endSession(Player player, CarrySession s) {
        boolean meterShown = s.charging && cfg().throwEnabled();
        sessions.remove(s.carrierId, s);
        cancelTasks(s);
        if (player != null) {
            clearChargeMeter(player, meterShown);
        }
        if (s.entity != null) {
            claimed.remove(s.entity.getUniqueId());
        }
    }

    /**
     * The meter lives on the carrier's thread, which a release from the carried entity's
     * side (e.g. a carried player quitting, on Folia) is not on.
     */
    private void clearChargeMeter(Player player, boolean meterShown) {
        if (scheduler.isOwnedByCurrentRegion(player)) {
            messages.clearCharge(player, meterShown);
            return;
        }
        try {
            scheduler.runAtEntity(player, task -> messages.clearCharge(player, meterShown));
        } catch (Throwable ignored) {
            // Carrier gone: nothing left on their screen to clear.
        }
    }

    private void cancelTasks(CarrySession s) {
        if (s.pendingChargeTask != null) {
            s.pendingChargeTask.cancel();
            s.pendingChargeTask = null;
        }
        if (s.chargeTask != null) {
            s.chargeTask.cancel();
            s.chargeTask = null;
        }
        if (s.maintenanceTask != null) {
            s.maintenanceTask.cancel();
            s.maintenanceTask = null;
        }
    }

    /**
     * Where to put the carried entity when the release can't be refused (the carrier quit or
     * died) or for the PACKET follow: a clear spot, else the carrier's block. Runs on the
     * carrier's thread, which owns the blocks around the carrier.
     */
    private static Location clearSpot(CarrySession s, Location desired, Location floor) {
        Location spot = EntityUtil.clearSpot(desired, floor, s.width, s.height);
        if (spot != null) {
            return spot;
        }
        // Nowhere is clear (e.g. a wide mob in a narrow corridor): centre it on the carrier's block.
        Location centred = floor.clone();
        centred.setX(floor.getBlockX() + 0.5);
        centred.setZ(floor.getBlockZ() + 0.5);
        return centred;
    }

    /** Whether the carried entity still exists. Off-region on Folia it can't be checked here; assume so. */
    private static boolean isPresent(Entity e) {
        try {
            return e != null && e.isValid();
        } catch (Throwable offRegion) {
            return true;
        }
    }

    private void restoreState(CarrySession s) {
        Entity e = s.entity;
        if (e == null || (!s.aiChanged && !s.invulnChanged)) {
            return;
        }
        if (scheduler.isOwnedByCurrentRegion(e)) {
            applyRestoreQuietly(s, e);
            return;
        }
        // Folia: the entity is owned by another region than the caller's (e.g. left behind
        // after the carrier teleported); restore it on its own thread.
        try {
            scheduler.runAtEntity(e, task -> {
                // Carried again before this ran: that carry already recovered it and owns its state now.
                if (!claimed.contains(e.getUniqueId())) {
                    applyRestoreQuietly(s, e);
                }
            });
        } catch (Throwable ignored) {
            // Plugin disabling: the pre-carry marks repair it when it next loads.
        }
    }

    private void applyRestoreQuietly(CarrySession s, Entity e) {
        try {
            applyRestore(s, e);
        } catch (Throwable ignored) {
            // Whatever is left marked is repaired when the entity next loads.
        }
    }

    private void applyRestore(CarrySession s, Entity e) {
        PersistentDataContainer pdc = e.getPersistentDataContainer();
        if (s.aiChanged && e instanceof LivingEntity) {
            ((LivingEntity) e).setAI(s.prevAi);
            pdc.remove(prevAiKey);
            s.aiChanged = false;
        }
        if (s.invulnChanged) {
            e.setInvulnerable(s.prevInvuln);
            pdc.remove(prevInvulnKey);
            s.invulnChanged = false;
        }
    }

    /**
     * Restore an entity that still has the pre-carry mark but isn't being carried right
     * now, i.e. it was saved to disk mid-carry. Call on the entity's own thread
     * (entity load / player join / pickup).
     */
    public void recoverIfOrphaned(Entity e) {
        PersistentDataContainer pdc = e.getPersistentDataContainer();
        Byte prevAi = readMark(pdc, prevAiKey);
        Byte prevInvuln = readMark(pdc, prevInvulnKey);
        if (prevAi == null && prevInvuln == null) {
            return;
        }
        for (CarrySession s : sessions.values()) {
            if (s.entity == e) {
                return; // this exact instance is live on someone's head
            }
        }
        if (prevAi != null) {
            if (e instanceof LivingEntity) {
                ((LivingEntity) e).setAI(prevAi != 0);
            }
            pdc.remove(prevAiKey);
        }
        if (prevInvuln != null) {
            e.setInvulnerable(prevInvuln != 0);
            pdc.remove(prevInvulnKey);
        }
    }

    /** get() throws on a value of another type under our key (e.g. set with /data); treat it as absent. */
    private static Byte readMark(PersistentDataContainer pdc, NamespacedKey key) {
        return pdc.has(key, PersistentDataType.BYTE) ? pdc.get(key, PersistentDataType.BYTE) : null;
    }
}
