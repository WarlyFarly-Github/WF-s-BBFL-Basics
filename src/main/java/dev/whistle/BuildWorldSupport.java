package dev.whistle;

import net.kyori.adventure.text.Component;
import net.kyori.adventure.text.format.NamedTextColor;
import org.bukkit.Bukkit;
import org.bukkit.Location;
import org.bukkit.World;
import org.bukkit.configuration.file.YamlConfiguration;
import org.bukkit.entity.Player;
import org.bukkit.entity.SulfurCube;
import org.bukkit.event.EventHandler;
import org.bukkit.event.EventPriority;
import org.bukkit.event.Listener;
import org.bukkit.event.entity.CreatureSpawnEvent;
import org.bukkit.event.player.PlayerCommandPreprocessEvent;
import org.bukkit.event.world.WorldUnloadEvent;
import org.bukkit.plugin.Plugin;
import org.bukkit.plugin.java.JavaPlugin;

import java.io.File;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.StandardCopyOption;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.logging.Logger;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Compatibility with the BuildWorld plugin, which keeps stadiums in worlds it loads, unloads and moves around:
 * <ul>
 *   <li>BuildWorld unloads a world as soon as it is empty (and reloads it on demand), so a stadium's saved locations
 *       would point at a world that no longer exists and the ball would be spawned into a dead world.
 *       Worlds that hold a stadium are kept loaded, and every world a stadium file names is loaded before the file is read.</li>
 *   <li>Essentials' /warp to a stadium whose world isn't loaded fails unless the player is already in that world, so the
 *       world is loaded (or woken up from BuildWorld's inactive folder) first.</li>
 *   <li>Region plugins such as WorldGuard can cancel a mob spawn made by a plugin; the football is allowed through.</li>
 * </ul>
 * BuildWorld itself is never modified: it is only reached by reflection, so it stays an optional dependency.
 */
final class BuildWorldSupport implements Listener {

    private static final List<String> DATA_FILES = List.of("stadiums.yml", "smashstadiums.yml", "onebouncestadiums.yml",
            "colorcoverstadiums.yml", "hotpotatostadiums.yml");
    private static final Pattern WORLD_LINE = Pattern.compile("^\\s*world:\\s*(.+?)\\s*$");

    /** True only while a football is being spawned (spawning is synchronous, so a plain flag is enough). */
    private static boolean spawningBall;
    private static boolean loggedUncancel;

    private final JavaPlugin plugin;

    BuildWorldSupport(JavaPlugin plugin) {
        this.plugin = plugin;
    }

    // ------------------------------------------------------------------ BuildWorld access (reflection)

    private static Plugin buildWorld() {
        Plugin bw = Bukkit.getPluginManager().getPlugin("BuildWorld");
        return bw != null && bw.isEnabled() ? bw : null;
    }

    private static boolean ask(String method, String worldName) {
        Plugin bw = buildWorld();
        if (bw == null) return false;
        try {
            Object database = bw.getClass().getMethod("getDatabaseManager").invoke(bw);
            Object answer = database.getClass().getMethod(method, String.class).invoke(database, worldName);
            return answer instanceof Boolean b && b;
        } catch (Throwable ignored) {
            return false;
        }
    }

    static boolean isBuildWorld(String worldName) {
        return ask("isBuildWorld", worldName);
    }

    private static boolean isInactive(String worldName) {
        return ask("isInactive", worldName);
    }

    /**
     * The loaded world with this name; if it isn't loaded and BuildWorld owns it, BuildWorld loads it (with its void
     * generator, border and rules). Null if it can't be loaded now (for example it is in BuildWorld's inactive folder).
     */
    static World ensureLoaded(String worldName) {
        World world = Bukkit.getWorld(worldName);
        if (world != null) return world;
        Plugin bw = buildWorld();
        if (bw == null || !isBuildWorld(worldName) || isInactive(worldName)) return null;
        try {
            Object manager = bw.getClass().getMethod("getWorldManager").invoke(bw);
            Object loaded = manager.getClass().getMethod("ensureWorldLoaded", String.class).invoke(manager, worldName);
            return loaded instanceof World w ? w : Bukkit.getWorld(worldName);
        } catch (Throwable t) {
            return Bukkit.getWorld(worldName);
        }
    }

    // ------------------------------------------------------------------ stadium files

    /** Every world named in one of our stadium files (read as plain text, so it works before the file is parsed). */
    private static Set<String> worldsIn(File file) {
        Set<String> worlds = new HashSet<>();
        if (!file.isFile()) return worlds;
        try {
            for (String line : Files.readAllLines(file.toPath())) {
                Matcher matcher = WORLD_LINE.matcher(line);
                if (!matcher.matches()) continue;
                String name = matcher.group(1);
                if (name.length() >= 2 && (name.startsWith("'") && name.endsWith("'") || name.startsWith("\"") && name.endsWith("\""))) {
                    name = name.substring(1, name.length() - 1);
                }
                if (!name.isEmpty()) worlds.add(name);
            }
        } catch (IOException ignored) {
            // an unreadable file is reported when it is loaded
        }
        return worlds;
    }

    /**
     * Call before reading a stadium file: loads every world it names (BuildWorld worlds are loaded on demand), so no
     * saved location is dropped because its world wasn't loaded yet. If a world still can't be loaded, the file is copied
     * to "<name>.missing-world.bak" once, because saving would otherwise write it back without those locations.
     */
    static void preload(Logger logger, File file) {
        Set<String> missing = new HashSet<>();
        for (String name : worldsIn(file)) {
            if (Bukkit.getWorld(name) == null && ensureLoaded(name) == null) missing.add(name);
        }
        if (missing.isEmpty()) return;
        logger.warning(file.getName() + " uses world(s) that aren't loaded: " + String.join(", ", missing)
                + ". Stadiums there stay unusable until the world is loaded and the server restarted.");
        File backup = new File(file.getParentFile(), file.getName() + ".missing-world.bak");
        if (backup.exists()) return;
        try {
            Files.copy(file.toPath(), backup.toPath(), StandardCopyOption.COPY_ATTRIBUTES);
            logger.warning("A copy of " + file.getName() + " was kept as " + backup.getName() + " so nothing is lost when it is saved.");
        } catch (IOException e) {
            logger.warning("Could not back up " + file.getName() + ": " + e.getMessage());
        }
    }

    private Set<String> stadiumWorlds() {
        Set<String> worlds = new HashSet<>();
        for (String fileName : DATA_FILES) {
            for (String name : worldsIn(new File(plugin.getDataFolder(), fileName))) worlds.add(name.toLowerCase());
        }
        return worlds;
    }

    // ------------------------------------------------------------------ the ball

    /** The same spot in the world that is loaded now (a Location can keep pointing at a world that was unloaded and reloaded). */
    static Location live(Location location) {
        World world = location.getWorld();
        if (world == null) return location;
        World current = Bukkit.getWorld(world.getName());
        if (current == null) current = ensureLoaded(world.getName());
        if (current == null || current == world) return location;
        return new Location(current, location.getX(), location.getY(), location.getZ(), location.getYaw(), location.getPitch());
    }

    static void beginBallSpawn() {
        spawningBall = true;
    }

    static void endBallSpawn() {
        spawningBall = false;
    }

    /** Explains in the log why a football that was just spawned isn't there. */
    static void reportFailedSpawn(Logger logger, Location at) {
        World world = at.getWorld();
        StringBuilder why = new StringBuilder();
        if (world == null) why.append("its world isn't loaded");
        else if (Bukkit.getWorld(world.getName()) != world) why.append("its world was unloaded");
        else if (!world.getWorldBorder().isInside(at)) why.append("the spot is outside the world border");
        else if (!world.isChunkLoaded(at.getBlockX() >> 4, at.getBlockZ() >> 4)) why.append("its chunk isn't loaded");
        else if (world.getDifficulty() == org.bukkit.Difficulty.PEACEFUL) why.append("the world's difficulty is peaceful, which removes the ball");
        else why.append("another plugin cancelled the spawn");
        logger.warning("The football could not be spawned at " + at.getBlockX() + ", " + at.getBlockY() + ", " + at.getBlockZ()
                + (world == null ? "" : " in " + world.getName()) + ": " + why + ".");
    }

    /** A region plugin (WorldGuard, say) may cancel mob spawns made by plugins; our own football is let through. */
    @EventHandler(priority = EventPriority.HIGHEST)
    public void onCreatureSpawn(CreatureSpawnEvent event) {
        if (!spawningBall || !event.isCancelled() || !(event.getEntity() instanceof SulfurCube)) return;
        event.setCancelled(false);
        if (!loggedUncancel) {
            loggedUncancel = true;
            plugin.getLogger().info("Another plugin (probably a region plugin such as WorldGuard) tried to block the football in "
                    + event.getLocation().getWorld().getName() + "; it was allowed.");
        }
    }

    // ------------------------------------------------------------------ keeping worlds loaded

    /**
     * BuildWorld unloads empty worlds on a timer and again whenever the last player leaves one. A world that holds one of
     * our stadiums stays loaded instead (only those automatic unloads are stopped: deleting a world still works).
     * Turn this off with buildworld.keep-stadium-worlds-loaded: false.
     */
    @EventHandler(priority = EventPriority.HIGHEST, ignoreCancelled = true)
    public void onWorldUnload(WorldUnloadEvent event) {
        if (!plugin.getConfig().getBoolean("buildworld.keep-stadium-worlds-loaded", true)) return;
        String name = event.getWorld().getName();
        if (buildWorld() == null || !isBuildWorld(name) || !fromAutoUnload()) return;
        if (stadiumWorlds().contains(name.toLowerCase())) event.setCancelled(true);
    }

    private static boolean fromAutoUnload() {
        return StackWalker.getInstance().walk(frames -> frames.anyMatch(f ->
                f.getClassName().equals("com.boshywashy.buildworld.managers.WorldManager")
                        && (f.getMethodName().equals("tryUnloadWorld") || f.getMethodName().contains("moveToInactive"))));
    }

    // ------------------------------------------------------------------ /warp to a stadium

    /**
     * Essentials can't warp to a world that isn't loaded, so before /warp <stadium> runs the stadium's world is loaded,
     * or woken up if BuildWorld moved it to its inactive folder (the warp is then run again once it is ready).
     */
    @EventHandler(priority = EventPriority.LOWEST, ignoreCancelled = true)
    public void onWarp(PlayerCommandPreprocessEvent event) {
        if (buildWorld() == null) return;
        String[] parts = event.getMessage().trim().split("\\s+");
        if (parts.length < 2 || !parts[0].startsWith("/")) return;
        String root = parts[0].substring(1).toLowerCase();
        int colon = root.indexOf(':');
        if (colon >= 0) root = root.substring(colon + 1);
        if (!root.equals("warp")) return;

        File file = new File(plugin.getDataFolder(), "stadiums.yml");
        if (!file.isFile()) return;
        String worldName = YamlConfiguration.loadConfiguration(file).getString("stadiums." + parts[1].toLowerCase() + ".center.world");
        if (worldName == null || Bukkit.getWorld(worldName) != null || !isBuildWorld(worldName)) return;

        Player player = event.getPlayer();
        String warp = parts[1];
        if (isInactive(worldName)) {
            event.setCancelled(true);
            player.sendMessage(Component.text("That stadium's world was asleep. Waking it up, you will be taken there in a moment...",
                    NamedTextColor.YELLOW));
            try {
                Plugin bw = buildWorld();
                Object manager = bw.getClass().getMethod("getWorldManager").invoke(bw);
                Runnable then = () -> {
                    if (player.isOnline()) player.performCommand("warp " + warp);
                };
                manager.getClass().getMethod("activateWorld", String.class, Runnable.class).invoke(manager, worldName, then);
            } catch (Throwable t) {
                player.sendMessage(Component.text("The world couldn't be woken up. Ask an admin.", NamedTextColor.RED));
            }
            return;
        }
        ensureLoaded(worldName); // loaded here, so Essentials finds it
    }
}
