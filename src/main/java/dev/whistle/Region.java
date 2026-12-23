package dev.whistle;

import org.bukkit.Bukkit;
import org.bukkit.Location;
import org.bukkit.World;
import org.bukkit.configuration.file.YamlConfiguration;

/**
 * The "stadium area" of a stadium: the box between /stadium stadiumpos1 and stadiumpos2 in the world it was built in
 * (its "build world"), and where that box has been copied to in the Stadium World.
 *
 * <p>While {@link #active} is false the stadium's own locations (centre, goals, bounds...) are in the build world.
 * Once it has been moved they all point into the Stadium World instead, shifted by the slot's offset, and the build
 * world keeps the original (the move is a copy). {@code pos1} and {@code pos2} always stay in the build world.</p>
 */
final class Region {

    /** The box a stadium occupies in the Stadium World. The height is the same as in the build world (no vertical shift). */
    record Slot(String world, int minX, int minY, int minZ, int sizeX, int sizeY, int sizeZ, int destX, int destZ) {
        int offsetX() {
            return destX - minX;
        }

        int offsetZ() {
            return destZ - minZ;
        }

        int maxX() {
            return minX + sizeX - 1;
        }

        int maxY() {
            return minY + sizeY - 1;
        }

        int maxZ() {
            return minZ + sizeZ - 1;
        }
    }

    /** The world pos1 and pos2 are in (the build world). */
    String posWorld;
    boolean has1;
    boolean has2;
    int x1;
    int y1;
    int z1;
    int x2;
    int y2;
    int z2;

    /** The reserved box in the Stadium World, once the stadium has been given one. Stays reserved while it is edited. */
    Slot slot;

    /** True while the stadium's locations point into the Stadium World. */
    boolean active;

    /** True while a copy for this stadium is queued or running (not saved). */
    boolean busy;

    /** True on the region of a generated copy: it is played on as it is, never copied again. */
    boolean instance;

    /** Marks this as the region of a copy of the stadium with that area. */
    void copyAreaFrom(Region template) {
        posWorld = template.posWorld;
        has1 = template.has1;
        has2 = template.has2;
        x1 = template.x1;
        y1 = template.y1;
        z1 = template.z1;
        x2 = template.x2;
        y2 = template.y2;
        z2 = template.z2;
        instance = true;
    }

    boolean hasPositions() {
        return has1 && has2 && posWorld != null;
    }

    void set(int which, String world, int x, int y, int z) {
        if (which == 1) {
            has1 = true;
            x1 = x;
            y1 = y;
            z1 = z;
        } else {
            has2 = true;
            x2 = x;
            y2 = y;
            z2 = z;
        }
        posWorld = world;
    }

    void clearPositions() {
        has1 = false;
        has2 = false;
        posWorld = null;
    }

    int minX() {
        return Math.min(x1, x2);
    }

    int minY() {
        return Math.min(y1, y2);
    }

    int minZ() {
        return Math.min(z1, z2);
    }

    int maxX() {
        return Math.max(x1, x2);
    }

    int maxY() {
        return Math.max(y1, y2);
    }

    int maxZ() {
        return Math.max(z1, z2);
    }

    int sizeX() {
        return maxX() - minX() + 1;
    }

    int sizeY() {
        return maxY() - minY() + 1;
    }

    int sizeZ() {
        return maxZ() - minZ() + 1;
    }

    long volume() {
        return (long) sizeX() * sizeY() * sizeZ();
    }

    String describeBox() {
        return sizeX() + " x " + sizeY() + " x " + sizeZ() + " blocks (" + minX() + ", " + minY() + ", " + minZ()
                + " to " + maxX() + ", " + maxY() + ", " + maxZ() + " in " + posWorld + ")";
    }

    /**
     * Whether a location is inside the box. Sideways it must be in a block of the box; vertically it may be up to
     * {@code yMargin} blocks outside (a player stands one block above the floor, a goal can reach past the top).
     */
    boolean contains(Location point, int yMargin) {
        if (!hasPositions() || point.getWorld() == null || !point.getWorld().getName().equals(posWorld)) return false;
        return point.getBlockX() >= minX() && point.getBlockX() <= maxX()
                && point.getBlockZ() >= minZ() && point.getBlockZ() <= maxZ()
                && point.getY() >= minY() - yMargin && point.getY() < maxY() + 1 + yMargin;
    }

    /** The build world, loading it first if BuildWorld has put it to sleep. Null if it can't be loaded. */
    World buildWorld() {
        return posWorld == null ? null : BuildWorldSupport.ensureLoaded(posWorld);
    }

    // ------------------------------------------------------------------ saving

    void write(YamlConfiguration yaml, String path) {
        String base = path + ".region";
        if (posWorld != null) yaml.set(base + ".world", posWorld);
        if (has1) {
            yaml.set(base + ".pos1.x", x1);
            yaml.set(base + ".pos1.y", y1);
            yaml.set(base + ".pos1.z", z1);
        }
        if (has2) {
            yaml.set(base + ".pos2.x", x2);
            yaml.set(base + ".pos2.y", y2);
            yaml.set(base + ".pos2.z", z2);
        }
        if (slot != null) {
            String s = base + ".slot";
            yaml.set(s + ".world", slot.world());
            yaml.set(s + ".min-x", slot.minX());
            yaml.set(s + ".min-y", slot.minY());
            yaml.set(s + ".min-z", slot.minZ());
            yaml.set(s + ".size-x", slot.sizeX());
            yaml.set(s + ".size-y", slot.sizeY());
            yaml.set(s + ".size-z", slot.sizeZ());
            yaml.set(s + ".dest-x", slot.destX());
            yaml.set(s + ".dest-z", slot.destZ());
        }
        if (active) yaml.set(base + ".active", true);
    }

    void read(YamlConfiguration yaml, String path) {
        String base = path + ".region";
        posWorld = yaml.getString(base + ".world");
        has1 = yaml.contains(base + ".pos1.x");
        has2 = yaml.contains(base + ".pos2.x");
        if (has1) {
            x1 = yaml.getInt(base + ".pos1.x");
            y1 = yaml.getInt(base + ".pos1.y");
            z1 = yaml.getInt(base + ".pos1.z");
        }
        if (has2) {
            x2 = yaml.getInt(base + ".pos2.x");
            y2 = yaml.getInt(base + ".pos2.y");
            z2 = yaml.getInt(base + ".pos2.z");
        }
        if (yaml.contains(base + ".slot.world")) {
            String s = base + ".slot";
            slot = new Slot(yaml.getString(s + ".world"), yaml.getInt(s + ".min-x"), yaml.getInt(s + ".min-y"),
                    yaml.getInt(s + ".min-z"), yaml.getInt(s + ".size-x"), yaml.getInt(s + ".size-y"),
                    yaml.getInt(s + ".size-z"), yaml.getInt(s + ".dest-x"), yaml.getInt(s + ".dest-z"));
        }
        active = yaml.getBoolean(base + ".active", false) && slot != null;
    }

    /** True if a world with this name is currently loaded. */
    static boolean loaded(String worldName) {
        return worldName != null && Bukkit.getWorld(worldName) != null;
    }
}
