package com.pickmobup.util;

import org.bukkit.Location;
import org.bukkit.World;
import org.bukkit.entity.Entity;
import org.bukkit.entity.Player;
import org.bukkit.util.BoundingBox;

import java.lang.reflect.Method;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;

public final class EntityUtil {

    private EntityUtil() {
    }

    // Cache of teleportAsync(Location) per runtime entity class. A class maps to
    // null once we know it has no such method (Spigot), avoiding repeated lookups.
    private static final Map<Class<?>, Method> ASYNC_CACHE = new ConcurrentHashMap<>();
    private static final Method ABSENT;

    static {
        Method marker;
        try {
            marker = Object.class.getMethod("toString");
        } catch (NoSuchMethodException e) {
            marker = null;
        }
        ABSENT = marker;
    }

    /**
     * Teleport an entity, preferring Paper/Folia's region-safe {@code teleportAsync}
     * when available and falling back to the synchronous Bukkit teleport otherwise.
     * Must be called on the entity's owning region thread.
     *
     * <p>Returns a future that completes once the teleport has actually landed.
     * This matters for anything that must run <em>after</em> the move (e.g. setting
     * velocity for a throw): {@code teleportAsync} finishes a tick later and resets
     * the entity's velocity, so callers must wait for completion before applying it.
     */
    public static CompletableFuture<Boolean> teleport(Entity entity, Location location) {
        Method async = ASYNC_CACHE.computeIfAbsent(entity.getClass(), clazz -> {
            try {
                return clazz.getMethod("teleportAsync", Location.class);
            } catch (NoSuchMethodException e) {
                return ABSENT; // Spigot: no teleportAsync
            }
        });

        if (async != null && async != ABSENT) {
            try {
                Object res = async.invoke(entity, location);
                if (res instanceof CompletableFuture) {
                    @SuppressWarnings("unchecked")
                    CompletableFuture<Boolean> future = (CompletableFuture<Boolean>) res;
                    return future;
                }
            } catch (Throwable t) {
                // Fall through to synchronous teleport.
            }
        }
        try {
            boolean ok = entity.teleport(location);
            return CompletableFuture.completedFuture(ok);
        } catch (Throwable ignored) {
            return CompletableFuture.completedFuture(false);
        }
    }

    /**
     * The first spot from {@code desired} down to {@code floor} (half a block at a time, each
     * tried as given and centred on its block) where an entity of this size doesn't start
     * inside a block, or null if there is none. Vanilla collision ignores a block the hitbox
     * already overlaps, so an entity put partly inside a wall walks or flies straight through
     * it. Reads blocks: call on the thread that owns them.
     */
    public static Location clearSpot(Location desired, Location floor, double width, double height) {
        double y = desired.getY();
        while (true) {
            Location at = desired.clone();
            at.setY(y);
            if (isClear(at, width, height)) {
                return at;
            }
            Location centred = at.clone();
            centred.setX(at.getBlockX() + 0.5);
            centred.setZ(at.getBlockZ() + 0.5);
            if (isClear(centred, width, height)) {
                return centred;
            }
            if (y <= floor.getY()) {
                return null;
            }
            y = Math.max(floor.getY(), y - 0.5);
        }
    }

    private static boolean isClear(Location at, double width, double height) {
        World world = at.getWorld();
        if (world == null) {
            return true;
        }
        double half = width / 2.0;
        double e = 1.0E-4; // standing on the floor or touching a wall is not being inside it
        BoundingBox box = new BoundingBox(
                at.getX() - half + e, at.getY() + e, at.getZ() - half + e,
                at.getX() + half - e, at.getY() + height - e, at.getZ() + half - e);
        for (int x = floor(box.getMinX()); x <= floor(box.getMaxX()); x++) {
            for (int y = floor(box.getMinY()); y <= floor(box.getMaxY()); y++) {
                for (int z = floor(box.getMinZ()); z <= floor(box.getMaxZ()); z++) {
                    // Block-relative boxes; air and plants have none.
                    for (BoundingBox part : world.getBlockAt(x, y, z).getCollisionShape().getBoundingBoxes()) {
                        if (part.shift(x, y, z).overlaps(box)) {
                            return false;
                        }
                    }
                }
            }
        }
        return true;
    }

    private static int floor(double v) {
        return (int) Math.floor(v);
    }

    public static String displayName(Entity entity) {
        if (entity instanceof Player) {
            return ((Player) entity).getName();
        }
        return prettify(entity.getType().name());
    }

    private static String prettify(String raw) {
        String[] parts = raw.toLowerCase(Locale.ROOT).split("_");
        StringBuilder sb = new StringBuilder();
        for (String part : parts) {
            if (part.isEmpty()) {
                continue;
            }
            if (sb.length() > 0) {
                sb.append(' ');
            }
            sb.append(Character.toUpperCase(part.charAt(0))).append(part.substring(1));
        }
        return sb.toString();
    }
}
