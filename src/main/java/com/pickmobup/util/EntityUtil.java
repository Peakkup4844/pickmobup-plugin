package com.pickmobup.util;

import org.bukkit.FluidCollisionMode;
import org.bukkit.Location;
import org.bukkit.World;
import org.bukkit.entity.Entity;
import org.bukkit.entity.Player;
import org.bukkit.util.BoundingBox;
import org.bukkit.util.Vector;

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

    /** Offsets from the block centre to try: a wide mob next to a wall needs to move off it. */
    private static final double[][] NUDGES = {
            {0, 0}, {0.5, 0}, {-0.5, 0}, {0, 0.5}, {0, -0.5},
            {0.5, 0.5}, {0.5, -0.5}, {-0.5, 0.5}, {-0.5, -0.5}};

    /**
     * A spot where an entity of this size doesn't start inside a block, or null if there is no
     * room for it here. Vanilla collision ignores a block the hitbox already overlaps, so an
     * entity put partly inside a wall walks or flies straight through it.
     *
     * <p>Tried from {@code desired} down to the carrier's feet, half a block at a time, then
     * half a block and a block higher (stairs, slabs). At each height: as given, centred on its
     * block, then nudged half a block aside, never to where a block separates it from the
     * carrier (to the side or above). Reads blocks: call on the thread that owns them.
     */
    public static Location clearSpot(Location desired, Location carrier, double width, double height) {
        double floor = carrier.getY();
        for (double y = desired.getY(); y > floor; y -= 0.5) {
            Location spot = clearAt(desired, y, carrier, width, height);
            if (spot != null) {
                return spot;
            }
        }
        for (double up = 0.0; up <= 1.0; up += 0.5) {
            Location spot = clearAt(desired, floor + up, carrier, width, height);
            if (spot != null) {
                return spot;
            }
        }
        return null;
    }

    private static Location clearAt(Location desired, double y, Location carrier,
                                    double width, double height) {
        Location at = desired.clone();
        at.setY(y);
        // Never up through a thin ceiling (a trapdoor over a crawling carrier).
        if (blockedAbove(carrier, y)) {
            return null;
        }
        if (isClear(at, width, height)) {
            return at;
        }
        // Around the block centre, then half a block from where it was asked for (a fence post
        // in the carrier's own block).
        for (double[] nudge : NUDGES) {
            Location aside = at.clone();
            aside.setX(at.getBlockX() + 0.5 + nudge[0]);
            aside.setZ(at.getBlockZ() + 0.5 + nudge[1]);
            if (isClear(aside, width, height) && !separated(carrier, aside, height)) {
                return aside;
            }
        }
        for (double[] nudge : NUDGES) {
            Location aside = at.clone().add(nudge[0], 0.0, nudge[1]);
            if (isClear(aside, width, height) && !separated(carrier, aside, height)) {
                return aside;
            }
        }
        return null;
    }

    private static boolean blockedAbove(Location carrier, double y) {
        double up = y - carrier.getY() - 0.1;
        World world = carrier.getWorld();
        return world != null && up > 1.0E-3 && world.rayTraceBlocks(carrier.clone().add(0.0, 0.1, 0.0),
                new Vector(0.0, 1.0, 0.0), up, FluidCollisionMode.NEVER, true) != null;
    }

    /** Whether a block (a pane, a fence, a wall) stands between the carrier and the spot. */
    private static boolean separated(Location carrier, Location spot, double height) {
        Vector towards = new Vector(spot.getX() - carrier.getX(), 0.0, spot.getZ() - carrier.getZ());
        double distance = towards.length();
        World world = carrier.getWorld();
        if (world == null || distance <= 1.0E-3) {
            return false;
        }
        towards.normalize();
        // At the carrier's knees (a fence reaches no higher than its own block for a ray) and at
        // the middle of the spot.
        double[] heights = {carrier.getY() + 0.5, spot.getY() + Math.min(height, 1.0) / 2.0};
        for (double y : heights) {
            Location from = carrier.clone();
            from.setY(y);
            if (world.rayTraceBlocks(from, towards, distance, FluidCollisionMode.NEVER, true) != null) {
                return true;
            }
        }
        return false;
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
            // One block lower too: fences, walls and gates stand 1.5 tall.
            for (int y = floor(box.getMinY()) - 1; y <= floor(box.getMaxY()); y++) {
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
