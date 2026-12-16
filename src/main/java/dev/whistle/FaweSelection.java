package dev.whistle;

import org.bukkit.Bukkit;
import org.bukkit.entity.Player;
import org.bukkit.plugin.Plugin;

/**
 * Reads a player's FAWE (or WorldEdit) selection. It goes through reflection so the plugin needs no WorldEdit
 * dependency to build, and still runs on a server without it.
 */
final class FaweSelection {

    /** The smallest box around the selection, as block coordinates in the named world. */
    record Box(String world, int minX, int minY, int minZ, int maxX, int maxY, int maxZ) { }

    /** Either the box, or a message saying why there is none. */
    record Result(Box box, String problem) { }

    private FaweSelection() { }

    static Result of(Player player) {
        Plugin worldEdit = Bukkit.getPluginManager().getPlugin("FastAsyncWorldEdit");
        if (worldEdit == null) worldEdit = Bukkit.getPluginManager().getPlugin("WorldEdit");
        if (worldEdit == null || !worldEdit.isEnabled()) return new Result(null, "FAWE isn't running on this server.");
        try {
            ClassLoader loader = worldEdit.getClass().getClassLoader();
            Class<?> adapter = Class.forName("com.sk89q.worldedit.bukkit.BukkitAdapter", true, loader);
            Class<?> api = Class.forName("com.sk89q.worldedit.WorldEdit", true, loader);
            Class<?> ownerType = Class.forName("com.sk89q.worldedit.session.SessionOwner", true, loader);
            Class<?> managerType = Class.forName("com.sk89q.worldedit.session.SessionManager", true, loader);
            Class<?> sessionType = Class.forName("com.sk89q.worldedit.LocalSession", true, loader);
            Class<?> worldType = Class.forName("com.sk89q.worldedit.world.World", true, loader);
            Class<?> regionType = Class.forName("com.sk89q.worldedit.regions.Region", true, loader);
            Class<?> vectorType = Class.forName("com.sk89q.worldedit.math.BlockVector3", true, loader);

            Object actor = adapter.getMethod("adapt", Player.class).invoke(null, player);
            Object manager = api.getMethod("getSessionManager").invoke(api.getMethod("getInstance").invoke(null));
            Object session = managerType.getMethod("get", ownerType).invoke(manager, actor);
            Object world = sessionType.getMethod("getSelectionWorld").invoke(session);
            if (world == null) return noSelection();

            Object region;
            try {
                region = sessionType.getMethod("getSelection", worldType).invoke(session, world);
            } catch (java.lang.reflect.InvocationTargetException e) {
                return noSelection(); // only one corner picked (IncompleteRegionException)
            }
            Object min = regionType.getMethod("getMinimumPoint").invoke(region);
            Object max = regionType.getMethod("getMaximumPoint").invoke(region);
            String name = (String) worldType.getMethod("getName").invoke(world);
            return new Result(new Box(name,
                    coordinate(vectorType, min, "X"), coordinate(vectorType, min, "Y"), coordinate(vectorType, min, "Z"),
                    coordinate(vectorType, max, "X"), coordinate(vectorType, max, "Y"), coordinate(vectorType, max, "Z")), null);
        } catch (ReflectiveOperationException | LinkageError e) {
            Bukkit.getLogger().warning("Couldn't read a FAWE selection: " + e);
            return new Result(null, "Couldn't read your FAWE selection. Check the server console.");
        }
    }

    private static Result noSelection() {
        return new Result(null, "Select both corners with FAWE first (//wand, or //pos1 and //pos2).");
    }

    private static int coordinate(Class<?> vectorType, Object vector, String axis) throws ReflectiveOperationException {
        return (int) vectorType.getMethod("getBlock" + axis).invoke(vector);
    }
}
