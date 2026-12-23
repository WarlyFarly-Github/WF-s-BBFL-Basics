package dev.whistle;

import net.kyori.adventure.text.Component;
import net.kyori.adventure.text.format.NamedTextColor;
import org.bukkit.Bukkit;
import org.bukkit.ChunkSnapshot;
import org.bukkit.Difficulty;
import org.bukkit.Location;
import org.bukkit.Material;
import org.bukkit.World;
import org.bukkit.WorldCreator;
import org.bukkit.block.Block;
import org.bukkit.block.BlockState;
import org.bukkit.block.TileState;
import org.bukkit.block.data.BlockData;
import org.bukkit.command.CommandSender;
import org.bukkit.entity.ArmorStand;
import org.bukkit.entity.Display;
import org.bukkit.entity.Entity;
import org.bukkit.entity.EntitySnapshot;
import org.bukkit.entity.Hanging;
import org.bukkit.entity.Interaction;
import org.bukkit.entity.ItemFrame;
import org.bukkit.entity.Player;
import org.bukkit.event.EventHandler;
import org.bukkit.event.EventPriority;
import org.bukkit.event.Listener;
import org.bukkit.event.block.BlockBreakEvent;
import org.bukkit.event.block.BlockExplodeEvent;
import org.bukkit.event.block.BlockPlaceEvent;
import org.bukkit.event.entity.CreatureSpawnEvent;
import org.bukkit.event.entity.EntityDamageByEntityEvent;
import org.bukkit.event.entity.EntityExplodeEvent;
import org.bukkit.event.hanging.HangingBreakByEntityEvent;
import org.bukkit.event.player.PlayerArmorStandManipulateEvent;
import org.bukkit.event.player.PlayerBucketEmptyEvent;
import org.bukkit.event.player.PlayerBucketFillEvent;
import org.bukkit.event.player.PlayerInteractEntityEvent;
import org.bukkit.generator.ChunkGenerator;
import org.bukkit.configuration.file.YamlConfiguration;
import org.bukkit.event.player.PlayerJoinEvent;
import org.bukkit.event.player.PlayerQuitEvent;
import org.bukkit.plugin.java.JavaPlugin;
import org.bukkit.scheduler.BukkitTask;
import org.bukkit.util.BoundingBox;

import java.io.File;
import java.io.IOException;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Comparator;
import java.util.EnumMap;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Random;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.function.BiConsumer;
import java.util.function.Predicate;
import java.util.function.Supplier;

/**
 * The Stadium World: a void world that stadiums are generated in only while they are being played on.
 *
 * <p>A stadium is built anywhere (its "build world") and marked with /stadium stadiumpos1 and stadiumpos2. That build
 * stays where it is, as the template. When a game starts, everything inside the box is copied into a free spot here and
 * the game is given its own copy of the stadium, with all of its points (goals, centre, spawns, bounds...) shifted to
 * it. Any number of games can be played on the same stadium at once, each on its own copy. When the game is over the
 * copy is deleted again.</p>
 *
 * <p>Copying and deleting run a few milliseconds per tick, so large stadiums never freeze the server.</p>
 */
final class StadiumWorld implements Listener {

    /** Stadiums are placed from this x/z on, which keeps the spawn platform around 0,0 free. */
    private static final int HUB_CLEARANCE = 64;
    /** Stadiums are packed into rows this wide (in blocks) before a new row is started. */
    private static final int ROW_LIMIT = 4096;
    /** Stadiums are always placed at least this many chunks apart, whatever the config says. */
    private static final int MIN_GAP_CHUNKS = 33;
    /** A copy is deleted once no game has used it for this many seconds (time to see the final result). */
    private static final int DELETE_AFTER_SECONDS = 10;
    private static final String PERMISSION_ADMIN = "wfsbbfl.stadium.admin";

    private final JavaPlugin plugin;
    private final World world;
    private final List<Source> sources = new ArrayList<>();
    /** Stadiums waiting to be generated; these go before wiping, so players aren't kept waiting. */
    private final ArrayDeque<Job> copies = new ArrayDeque<>();
    private final ArrayDeque<Job> wipes = new ArrayDeque<>();
    /** The copies that exist in the Stadium World for games. */
    private final List<Instance> instances = new ArrayList<>();
    /** Players waiting for their stadium to be generated. */
    private final Map<UUID, Job> waiting = new HashMap<>();
    private final File instanceFile;
    /** Slots that are waiting to be wiped: nothing may be placed there yet. */
    private final List<Region.Slot> clearing = new ArrayList<>();
    private final Map<Material, Boolean> tileCache = new EnumMap<>(Material.class);
    private Job current;
    private BukkitTask worker;

    private static final class Source {
        final String kind;
        final Supplier<? extends Collection<? extends WorldStadium>> stadiums;
        final Runnable save;
        Predicate<WorldStadium> inUse = s -> false;

        Source(String kind, Supplier<? extends Collection<? extends WorldStadium>> stadiums, Runnable save) {
            this.kind = kind;
            this.stadiums = stadiums;
            this.save = save;
        }
    }

    /** One generated copy of a stadium. */
    private static final class Instance {
        final WorldStadium stadium;
        final Region.Slot slot;
        /** Where each player was before the game, in case they are still in the copy when it is deleted. */
        final Map<UUID, Location> origins = new HashMap<>();
        final List<int[]> tickets = new ArrayList<>();
        int idleSeconds;
        boolean deleting;

        Instance(WorldStadium stadium, Region.Slot slot) {
            this.stadium = stadium;
            this.slot = slot;
        }
    }

    StadiumWorld(JavaPlugin plugin) {
        this.plugin = plugin;
        this.world = createWorld();
        this.instanceFile = new File(plugin.getDataFolder(), "stadium-instances.yml");
        if (world != null) {
            // Copies left behind by a restart or a crash: nothing may be placed there until they are wiped.
            List<Region.Slot> leftovers = readInstanceFile();
            clearing.addAll(leftovers);
            // Runs once every kind of stadium has registered and been loaded.
            Bukkit.getScheduler().runTaskLater(plugin, () -> {
                for (Region.Slot slot : leftovers) wipes.add(new Job(slot));
                removePermanentCopies();
                if (!wipes.isEmpty()) startWorker();
            }, 2L);
            Bukkit.getScheduler().runTaskTimer(plugin, this::deleteFinished, 20L, 20L);
            // NOT peaceful: the football is a mob, and peaceful difficulty removes it a moment after it spawns.
            // (Set every start, in case an earlier version left the world on peaceful.) Natural mob spawns are
            // cancelled in onNaturalSpawn instead.
            world.setDifficulty(Difficulty.NORMAL);
            world.setSpawnFlags(true, true);
            buildHub();
            Bukkit.getScheduler().runTaskTimer(plugin, () -> {
                world.setTime(6000);
                world.setStorm(false);
            }, 100L, 100L);
        }
    }

    // ------------------------------------------------------------------ the world

    private static final class VoidGenerator extends ChunkGenerator {
        @Override
        public boolean shouldGenerateNoise() {
            return false;
        }

        @Override
        public boolean shouldGenerateSurface() {
            return false;
        }

        @Override
        public boolean shouldGenerateCaves() {
            return false;
        }

        @Override
        public boolean shouldGenerateDecorations() {
            return false;
        }

        @Override
        public boolean shouldGenerateMobs() {
            return false;
        }

        @Override
        public boolean shouldGenerateStructures() {
            return false;
        }

        @Override
        public Location getFixedSpawnLocation(World world, Random random) {
            return new Location(world, 0.5, 65, 0.5);
        }
    }

    private String configuredName() {
        String name = plugin.getConfig().getString("stadium-world.name", "stadium_world");
        return name == null || name.isBlank() ? "stadium_world" : name.trim();
    }

    private World createWorld() {
        String name = configuredName();
        World existing = Bukkit.getWorld(name);
        if (existing != null) return existing;
        try {
            // The generator has to be given every time the world is loaded, or Paper would generate normal terrain.
            World created = new WorldCreator(name).generator(new VoidGenerator()).generateStructures(false).createWorld();
            if (created == null) {
                plugin.getLogger().severe("Could not create the Stadium World '" + name + "'.");
                return null;
            }
            created.setSpawnLocation(0, 65, 0);
            plugin.getLogger().info("Created the Stadium World '" + name + "'.");
            return created;
        } catch (Throwable t) {
            plugin.getLogger().log(java.util.logging.Level.SEVERE, "Could not create the Stadium World '" + name + "'", t);
            return null;
        }
    }

    /** A small platform to arrive on, away from where stadiums are placed (they start at x/z 64). */
    private void buildHub() {
        if (world.getBlockAt(0, 64, 0).getType() != Material.AIR) return;
        for (int x = -4; x <= 4; x++) {
            for (int z = -4; z <= 4; z++) {
                world.getBlockAt(x, 64, z).setType(Material.STONE_BRICKS, false);
            }
        }
    }

    /** Null if the world could not be created (the log says why). */
    World world() {
        return world;
    }

    boolean isStadiumWorld(World other) {
        return world != null && other != null && world.getName().equals(other.getName());
    }

    Location hub() {
        return new Location(world, 0.5, 65, 0.5);
    }

    /** Each kind of stadium registers its stadiums, and how to save them. */
    void register(String kind, Supplier<? extends Collection<? extends WorldStadium>> stadiums, Runnable save) {
        sources.add(new Source(kind, stadiums, save));
    }

    /** A copy is kept for as long as this says a game is being played on it. */
    void setInUse(String kind, Predicate<WorldStadium> inUse) {
        for (Source source : sources) {
            if (source.kind.equals(kind)) source.inUse = inUse;
        }
    }

    private boolean inUse(WorldStadium stadium) {
        for (Source source : sources) {
            if (source.kind.equals(stadium.kind())) return source.inUse.test(stadium);
        }
        return false;
    }

    void shutdown() {
        if (worker != null) worker.cancel();
        worker = null;
        // Nobody may be left standing in a copy that is wiped at the next start.
        for (Instance instance : instances) evacuate(instance.slot, instance.origins);
        copies.clear();
        wipes.clear();
        waiting.clear();
        current = null;
    }

    // ------------------------------------------------------------------ settings

    private int gap() {
        int min = MIN_GAP_CHUNKS * 16;
        return roundUp16(Math.max(min, plugin.getConfig().getInt("stadium-world.gap", min)));
    }

    private int maxSize() {
        return Math.max(16, plugin.getConfig().getInt("stadium-world.max-size", 512));
    }

    private long maxVolume() {
        return Math.max(1000, plugin.getConfig().getLong("stadium-world.max-volume", 8_000_000L));
    }

    private long budgetNanos() {
        int millis = Math.max(5, Math.min(45, plugin.getConfig().getInt("stadium-world.copy-millis-per-tick", 20)));
        return millis * 1_000_000L;
    }

    private boolean copyEntities() {
        return plugin.getConfig().getBoolean("stadium-world.copy-entities", true);
    }

    // ------------------------------------------------------------------ the stadium area (pos1 / pos2)

    /**
     * What is wrong with the stadium's area, as "missing parts" for a message ("Still missing: ..."). Empty when
     * stadiumpos1 and stadiumpos2 are set, the box is a sensible size and every part of the stadium is inside it.
     */
    List<String> problems(WorldStadium stadium) {
        List<String> list = new ArrayList<>();
        Region r = stadium.region();
        String cmd = "/" + stadium.command();
        if (!r.has1 && !r.has2) {
            list.add("stadium area (" + cmd + " stadiumpos1 and " + cmd + " stadiumpos2: two opposite corners of a box around everything to copy)");
            return list;
        }
        if (!r.has1 || !r.has2) {
            String missing = r.has1 ? "stadiumpos2" : "stadiumpos1";
            list.add("stadium area corner (" + cmd + " " + missing + ")");
            return list;
        }
        if (r.active) return list; // its points are in the Stadium World (only if its build world is gone)

        World build = r.buildWorld();
        if (build == null) {
            list.add("the world of the stadium area (" + r.posWorld + ") to be loaded");
            return list;
        }
        if (isStadiumWorld(build)) {
            list.add("a stadium area in the world you built it in (it is set inside the Stadium World itself)");
            return list;
        }
        if (r.sizeX() > maxSize() || r.sizeZ() > maxSize() || r.volume() > maxVolume()) {
            list.add("a smaller stadium area (" + r.sizeX() + " x " + r.sizeY() + " x " + r.sizeZ() + " blocks; at most "
                    + maxSize() + " wide and deep and " + maxVolume() + " blocks in total)");
        }
        if (world != null && (r.minY() < world.getMinHeight() || r.maxY() >= world.getMaxHeight())) {
            list.add("a stadium area between height " + world.getMinHeight() + " and " + (world.getMaxHeight() - 1));
        }

        List<Location> points = new ArrayList<>();
        stadium.relocate(l -> {
            points.add(l);
            return l;
        });
        int outside = 0;
        Location first = null;
        for (Location point : points) {
            if (!r.contains(point, 2)) {
                outside++;
                if (first == null) first = point;
            }
        }
        if (outside > 0) {
            list.add("every point of the stadium inside the stadium area (" + outside + " " + (outside == 1 ? "is" : "are")
                    + " outside it, the first at " + first.getBlockX() + ", " + first.getBlockY() + ", " + first.getBlockZ() + ")");
        }
        return list;
    }

    /** Sets pos1 (which = 1) or pos2 (which = 2) to the block the player stands in. Sends the result to the player. */
    void setPos(Player player, WorldStadium stadium, int which, Runnable save) {
        Region r = stadium.region();
        String cmd = "/" + stadium.command();
        if (r.busy) {
            error(player, stadium.stadiumName() + " is being copied to the Stadium World right now. Try again in a moment.");
            return;
        }
        if (r.active) {
            error(player, stadium.stadiumName() + " is in the Stadium World. Use " + cmd + " edit " + stadium.stadiumName()
                    + " to bring it back to your build world first, then set the stadium area there.");
            return;
        }
        if (isStadiumWorld(player.getWorld())) {
            error(player, "Stand in the world you built the stadium in, not in the Stadium World itself.");
            return;
        }
        Location here = player.getLocation().getBlock().getLocation();
        boolean otherWorld = r.posWorld != null && !r.posWorld.equals(here.getWorld().getName());
        if (otherWorld) r.clearPositions();
        r.set(which, here.getWorld().getName(), here.getBlockX(), here.getBlockY(), here.getBlockZ());
        save.run();

        Component message = Component.text("Set stadiumpos" + which + " of " + stadium.stadiumName() + " to "
                + here.getBlockX() + ", " + here.getBlockY() + ", " + here.getBlockZ() + ".", NamedTextColor.GREEN);
        if (otherWorld) {
            message = message.append(Component.text(" (The other corner was in a different world, so it was cleared.)", NamedTextColor.YELLOW));
        }
        if (r.hasPositions()) {
            message = message.append(Component.text(" The stadium area is now " + r.describeBox() + ".", NamedTextColor.GREEN));
        } else {
            String other = which == 1 ? "stadiumpos2" : "stadiumpos1";
            message = message.append(Component.text(" Now set " + other + " in the opposite corner.", NamedTextColor.YELLOW));
        }
        player.sendMessage(message);
    }

    /** Sets both corners at once from the player's FAWE selection. Sends the result to the player. */
    void setPosFromSelection(Player player, WorldStadium stadium, Runnable save) {
        Region r = stadium.region();
        if (r.busy) {
            error(player, stadium.stadiumName() + " is being copied to the Stadium World right now. Try again in a moment.");
            return;
        }
        if (r.active) {
            String cmd = "/" + stadium.command();
            error(player, stadium.stadiumName() + " is in the Stadium World. Use " + cmd + " edit " + stadium.stadiumName()
                    + " to bring it back to your build world first, then set the stadium area there.");
            return;
        }
        FaweSelection.Result selection = FaweSelection.of(player);
        FaweSelection.Box box = selection.box();
        if (box == null) {
            error(player, selection.problem());
            return;
        }
        World built = Bukkit.getWorld(box.world());
        if (built == null || isStadiumWorld(built)) {
            error(player, "Make your selection in the world you built the stadium in, not in the Stadium World.");
            return;
        }
        r.set(1, built.getName(), box.minX(), box.minY(), box.minZ());
        r.set(2, built.getName(), box.maxX(), box.maxY(), box.maxZ());
        save.run();
        player.sendMessage(Component.text("Set stadiumpos1 and stadiumpos2 of " + stadium.stadiumName()
                + " from your FAWE selection. The stadium area is now " + r.describeBox() + ".", NamedTextColor.GREEN));
    }

    /** The "Stadium area" and "Stadium World" lines for a stadium's info output. */
    List<Component> infoLines(WorldStadium stadium) {
        Region r = stadium.region();
        List<Component> lines = new ArrayList<>();
        lines.add(statusLine("Stadium area", r.hasPositions() ? r.describeBox()
                : r.has1 || r.has2 ? "only one corner set" : null));
        String where;
        if (r.active) {
            where = "kept in " + worldName() + " (its build world couldn't be loaded)";
        } else {
            long copiesNow = instances.stream().filter(i -> i.stadium.kind().equals(stadium.kind())
                    && i.stadium.stadiumName().equalsIgnoreCase(stadium.stadiumName())).count();
            where = "generated for each game (" + copiesNow + " right now)";
        }
        lines.add(statusLine("In the Stadium World", where));
        return lines;
    }

    private String worldName() {
        return world == null ? configuredName() : world.getName();
    }

    // ------------------------------------------------------------------ generating stadiums for games

    /** Whether games on this stadium get their own copy. Without a usable stadium area they are played where it is. */
    boolean canCopy(WorldStadium stadium) {
        Region r = stadium.region();
        return world != null && !r.instance && !r.active && r.hasPositions() && r.buildWorld() != null
                && problems(stadium).isEmpty();
    }

    /**
     * Generates a copy of the stadium for these players, then calls {@code ready} with it and with the players who are
     * still waiting. Returns why it can't, or null once it is queued.
     *
     * @param origins where players go back to, if not where they are standing now
     * @param failed  called instead of {@code ready} if the copy can't be made
     */
    <T extends WorldStadium> String prepare(T template, Collection<? extends Player> players, Map<UUID, Location> origins,
                                            BiConsumer<T, List<Player>> ready, Runnable failed) {
        for (Player player : players) {
            if (waiting.containsKey(player.getUniqueId())) return player.getName() + " is already waiting for a game to start.";
        }
        Job job = new Job(template, (copy, list) -> {
            @SuppressWarnings("unchecked")
            T typed = (T) copy;
            ready.accept(typed, list);
        }, failed);
        for (Player player : players) {
            UUID id = player.getUniqueId();
            waiting.put(id, job);
            job.players.add(id);
            job.origins.put(id, origins.getOrDefault(id, player.getLocation()).clone());
            if (origins.containsKey(id)) job.sendBack = true;
            player.sendMessage(Component.text("Generating " + template.stadiumName() + "...", NamedTextColor.GRAY));
        }
        copies.add(job);
        startWorker();
        return null;
    }

    boolean isWaiting(UUID id) {
        return waiting.containsKey(id);
    }

    /** The player gives up their place in a game that is still being generated. False if they weren't waiting. */
    boolean stopWaiting(UUID id) {
        Job job = waiting.remove(id);
        if (job == null) return false;
        Player player = Bukkit.getPlayer(id);
        Location back = job.origins.get(id);
        if (job.sendBack && player != null && back != null) player.teleport(back); // out of the quickmatch lobby
        return true;
    }

    /** Deletes every copy that no game has used for a little while. */
    private void deleteFinished() {
        for (Instance instance : instances) {
            if (instance.deleting) continue;
            instance.idleSeconds = inUse(instance.stadium) ? 0 : instance.idleSeconds + 1;
            if (instance.idleSeconds >= DELETE_AFTER_SECONDS) {
                instance.deleting = true;
                wipes.add(new Job(instance));
                startWorker();
            }
        }
    }

    // ------------------------------------------------------------------ old commands and permanent copies

    /** /xxx move <name>: stadiums are no longer moved by hand. */
    void handleMove(Player player, WorldStadium stadium, Runnable save) {
        player.sendMessage(Component.text("Stadiums don't need moving any more: a copy of " + stadium.stadiumName()
                + " is generated whenever a game is played on it, and deleted afterwards.", NamedTextColor.YELLOW));
    }

    void handleMoveAll(Player player, Collection<? extends WorldStadium> all, Runnable save) {
        player.sendMessage(Component.text("Stadiums don't need moving any more: copies are generated when games are played.",
                NamedTextColor.YELLOW));
    }

    /** Called right after a reviewer accepted a stadium. */
    void afterApproval(Player reviewer, WorldStadium stadium, Runnable save) {
        List<String> missing = problems(stadium);
        if (!missing.isEmpty()) {
            reviewer.sendMessage(Component.text("It is approved, but games can't get their own copy of it. Still missing: "
                    + String.join(", ", missing) + ".", NamedTextColor.RED));
        }
    }

    /** Earlier versions kept every stadium in the Stadium World: point them back at their builds and wipe the copies. */
    private void removePermanentCopies() {
        for (Source source : sources) {
            boolean changed = false;
            for (WorldStadium stadium : source.stadiums.get()) {
                Region r = stadium.region();
                if (r.slot == null) continue;
                String problem = unmove(stadium, source.save);
                if (problem != null) {
                    plugin.getLogger().warning(stadium.stadiumName() + " stays in the Stadium World: " + problem);
                    continue;
                }
                release(stadium);
                changed = true;
            }
            if (changed) source.save.run();
        }
    }

    /**
     * Points a stadium that is kept in the Stadium World back at its build world. Returns why that isn't possible, or
     * null (also when there is nothing to do).
     */
    String unmove(WorldStadium stadium, Runnable save) {
        Region r = stadium.region();
        if (!r.active || r.slot == null) return null;
        World back = BuildWorldSupport.ensureLoaded(r.slot.world());
        if (back == null) {
            return "The world it was built in (" + r.slot.world() + ") isn't loaded, so it can't be brought back. Ask an admin.";
        }
        int dx = -r.slot.offsetX();
        int dz = -r.slot.offsetZ();
        stadium.relocate(l -> isStadiumWorld(l.getWorld()) ? shift(l, back, dx, 0, dz) : l);
        r.active = false;
        save.run();
        return null;
    }

    /** A deleted stadium gives up any place it still has in the Stadium World. Copies being played on stay. */
    void release(WorldStadium stadium) {
        Region r = stadium.region();
        Region.Slot slot = r.slot;
        r.slot = null;
        r.active = false;
        if (slot == null || world == null) return;
        clearing.add(slot);
        writeInstanceFile();
        wipes.add(new Job(slot));
        startWorker();
    }

    private static Location shift(Location l, World to, int dx, int dy, int dz) {
        return new Location(to, l.getX() + dx, l.getY() + dy, l.getZ() + dz, l.getYaw(), l.getPitch());
    }

    // ------------------------------------------------------------------ remembering the copies

    private void writeInstanceFile() {
        YamlConfiguration yaml = new YamlConfiguration();
        List<String> slots = new ArrayList<>();
        for (Region.Slot s : usedSlots()) {
            slots.add(s.world() + ";" + s.minX() + ";" + s.minY() + ";" + s.minZ() + ";" + s.sizeX() + ";" + s.sizeY()
                    + ";" + s.sizeZ() + ";" + s.destX() + ";" + s.destZ());
        }
        yaml.set("slots", slots);
        try {
            yaml.save(instanceFile);
        } catch (IOException e) {
            plugin.getLogger().warning("Could not save " + instanceFile.getName() + ": " + e.getMessage());
        }
    }

    private List<Region.Slot> readInstanceFile() {
        List<Region.Slot> slots = new ArrayList<>();
        if (!instanceFile.isFile()) return slots;
        for (String line : YamlConfiguration.loadConfiguration(instanceFile).getStringList("slots")) {
            String[] p = line.split(";");
            if (p.length != 9) continue;
            int[] n = new int[8];
            try {
                for (int i = 0; i < 8; i++) n[i] = Integer.parseInt(p[i + 1]);
            } catch (NumberFormatException e) {
                continue;
            }
            slots.add(new Region.Slot(p[0], n[0], n[1], n[2], n[3], n[4], n[5], n[6], n[7]));
        }
        return slots;
    }

    /** Every place taken by a copy: being generated, played on or waiting to be wiped. */
    private List<Region.Slot> usedSlots() {
        List<Region.Slot> slots = new ArrayList<>(clearing);
        for (Instance instance : instances) slots.add(instance.slot);
        if (current != null && current.template != null && current.slot != null && current.phase != Phase.DONE) {
            slots.add(current.slot);
        }
        return slots;
    }

    // ------------------------------------------------------------------ finding a place

    private static int roundUp16(int value) {
        return (value + 15) / 16 * 16;
    }

    private List<Region.Slot> occupied() {
        List<Region.Slot> slots = usedSlots();
        for (Source source : sources) {
            for (WorldStadium other : source.stadiums.get()) {
                if (other.region().slot != null) slots.add(other.region().slot);
            }
        }
        return slots;
    }

    /**
     * The first free spot (lowest z, then lowest x, on a 16 block grid) where a box of this size fits with a gap
     * around it to every other stadium, so stadiums can never overlap or touch. Returns {x, z}, or null if there is none.
     */
    private int[] allocate(int sizeX, int sizeZ) {
        int gap = gap();
        int w = roundUp16(sizeX);
        int d = roundUp16(sizeZ);
        List<Region.Slot> taken = occupied();

        List<int[]> candidates = new ArrayList<>();
        candidates.add(new int[] {HUB_CLEARANCE, HUB_CLEARANCE});
        int farthestZ = HUB_CLEARANCE;
        for (Region.Slot slot : taken) {
            int sw = roundUp16(slot.sizeX());
            int sd = roundUp16(slot.sizeZ());
            candidates.add(new int[] {slot.destX() + sw + gap, slot.destZ()});
            candidates.add(new int[] {slot.destX(), slot.destZ() + sd + gap});
            farthestZ = Math.max(farthestZ, slot.destZ() + sd + gap);
        }
        candidates.add(new int[] {HUB_CLEARANCE, farthestZ});
        candidates.sort(Comparator.<int[]>comparingInt(c -> c[1]).thenComparingInt(c -> c[0]));

        for (int[] c : candidates) {
            if (c[0] + w - HUB_CLEARANCE > ROW_LIMIT) continue;
            boolean free = true;
            for (Region.Slot slot : taken) {
                int sw = roundUp16(slot.sizeX());
                int sd = roundUp16(slot.sizeZ());
                boolean apartX = c[0] + w + gap <= slot.destX() || slot.destX() + sw + gap <= c[0];
                boolean apartZ = c[1] + d + gap <= slot.destZ() || slot.destZ() + sd + gap <= c[1];
                if (!apartX && !apartZ) {
                    free = false;
                    break;
                }
            }
            if (free) return c;
        }
        return null;
    }

    // ------------------------------------------------------------------ the copy jobs

    private enum Phase { START, CLEAR, LOAD, COPY, ENTITIES, DONE }

    private final class Job {
        final WorldStadium template; // null for a job that only wipes a slot
        final Instance instance;     // the copy being deleted, if the wipe is one
        final BiConsumer<WorldStadium, List<Player>> ready;
        final Runnable failed;
        final List<UUID> players = new ArrayList<>();
        boolean sendBack; // players are waiting somewhere other than where they came from
        final Map<UUID, Location> origins = new HashMap<>();
        Region.Slot clearSlot;
        Region.Slot slot;
        World srcWorld;
        Phase phase = Phase.START;
        Columns columns;
        ChunkSnapshot snapshot;
        final List<int[]> tickets = new ArrayList<>();     // build world chunks, while copying
        final List<int[]> destTickets = new ArrayList<>(); // Stadium World chunks, while the copy exists
        boolean loadStarted;
        boolean loadDone;
        Throwable loadError;
        long blocks;

        Job(WorldStadium template, BiConsumer<WorldStadium, List<Player>> ready, Runnable failed) {
            this.template = template;
            this.instance = null;
            this.ready = ready;
            this.failed = failed;
        }

        Job(Region.Slot clearOnly) {
            this.template = null;
            this.instance = null;
            this.ready = null;
            this.failed = null;
            this.clearSlot = clearOnly;
        }

        Job(Instance instance) {
            this.template = null;
            this.instance = instance;
            this.ready = null;
            this.failed = null;
            this.clearSlot = instance.slot;
        }
    }

    /** Walks the columns of a box one chunk at a time (so chunks are visited once, in order). */
    private static final class Columns {
        final int minX;
        final int maxX;
        final int minZ;
        final int maxZ;
        final int minCX;
        final int minCZ;
        final int chunksWide;
        final int chunkCount;
        int chunk;
        int k;
        boolean entered;
        boolean chunkChanged;
        int cx;
        int cz;
        int x0;
        int z0;
        int w;
        int count;
        int x;
        int z;

        Columns(int minX, int minZ, int maxX, int maxZ) {
            this.minX = minX;
            this.maxX = maxX;
            this.minZ = minZ;
            this.maxZ = maxZ;
            this.minCX = minX >> 4;
            this.minCZ = minZ >> 4;
            this.chunksWide = (maxX >> 4) - minCX + 1;
            this.chunkCount = chunksWide * ((maxZ >> 4) - minCZ + 1);
        }

        /** Moves to the next column. Returns false once every column has been visited. */
        boolean advance() {
            if (chunk >= chunkCount) return false;
            if (!entered) {
                cx = minCX + chunk % chunksWide;
                cz = minCZ + chunk / chunksWide;
                x0 = Math.max(minX, cx << 4);
                z0 = Math.max(minZ, cz << 4);
                w = Math.min(maxX, (cx << 4) + 15) - x0 + 1;
                count = w * (Math.min(maxZ, (cz << 4) + 15) - z0 + 1);
                k = 0;
                entered = true;
                chunkChanged = true;
            } else {
                chunkChanged = false;
            }
            x = x0 + k % w;
            z = z0 + k / w;
            k++;
            if (k >= count) {
                chunk++;
                entered = false;
            }
            return true;
        }
    }

    private void startWorker() {
        if (worker != null) return;
        worker = Bukkit.getScheduler().runTaskTimer(plugin, this::run, 1L, 1L);
    }

    private void run() {
        if (current == null) {
            current = copies.isEmpty() ? wipes.poll() : copies.poll();
            if (current == null) {
                worker.cancel();
                worker = null;
                return;
            }
        }
        boolean finished;
        try {
            finished = step(current);
        } catch (Throwable t) {
            plugin.getLogger().log(java.util.logging.Level.SEVERE, "Generating or deleting a stadium failed", t);
            fail(current, "an unexpected error happened (see the server log)");
            finished = true;
        }
        if (finished) current = null;
    }

    /** Runs the current job for a slice of the tick. Returns true when the job is over (done or failed). */
    private boolean step(Job job) {
        long deadline = System.nanoTime() + budgetNanos();
        switch (job.phase) {
            case START -> {
                if (world == null) {
                    fail(job, "the Stadium World isn't available");
                    return true;
                }
                if (job.template == null) {
                    if (job.instance != null) evacuate(job.instance.slot, job.instance.origins);
                    startClear(job, job.clearSlot);
                    return false;
                }
                if (job.players.stream().noneMatch(id -> waiting.get(id) == job)) { // everyone left
                    job.failed.run();
                    return true;
                }
                Region r = job.template.region();
                job.srcWorld = BuildWorldSupport.ensureLoaded(r.posWorld);
                if (job.srcWorld == null) {
                    fail(job, "the world " + r.posWorld + " isn't loaded");
                    return true;
                }
                int[] at = allocate(r.sizeX(), r.sizeZ());
                if (at == null) {
                    fail(job, "there is no room left in the Stadium World");
                    return true;
                }
                job.slot = new Region.Slot(r.posWorld, r.minX(), r.minY(), r.minZ(), r.sizeX(), r.sizeY(), r.sizeZ(), at[0], at[1]);
                writeInstanceFile(); // so it gets wiped even if the server stops halfway
                job.phase = Phase.LOAD;
            }
            case CLEAR -> {
                Region.Slot slot = job.clearSlot;
                while (job.columns.advance()) {
                    clearColumn(job.columns.x, job.columns.z, slot.minY(), slot.maxY());
                    if (System.nanoTime() >= deadline) return false;
                }
                removeEntities(slot);
                if (job.instance != null) {
                    releaseTickets(world, job.instance.tickets);
                    instances.remove(job.instance);
                } else {
                    clearing.remove(slot);
                }
                job.phase = Phase.DONE;
                writeInstanceFile();
                return true;
            }
            case LOAD -> {
                if (!job.loadStarted) {
                    job.loadStarted = true;
                    startLoading(job);
                    return false;
                }
                if (!job.loadDone) return false;
                if (job.loadError != null) {
                    fail(job, "the stadium's chunks could not be loaded");
                    return true;
                }
                job.columns = new Columns(job.slot.minX(), job.slot.minZ(), job.slot.maxX(), job.slot.maxZ());
                job.phase = Phase.COPY;
            }
            case COPY -> {
                if (!copySlice(job, deadline)) return false;
                job.phase = Phase.ENTITIES;
            }
            case ENTITIES -> {
                if (copyEntities()) copyEntitiesOf(job);
                releaseTickets(job.srcWorld, job.tickets);
                handOver(job);
                return true;
            }
            default -> {
                return true;
            }
        }
        return false;
    }

    /** The copy is built: makes a stadium whose points are in it, and starts the game. */
    private void handOver(Job job) {
        Region.Slot slot = job.slot;
        int dx = slot.offsetX();
        int dz = slot.offsetZ();
        WorldStadium copy = job.template.copy();
        copy.relocate(l -> l.getWorld() != null && l.getWorld().getName().equals(slot.world())
                ? shift(l, world, dx, 0, dz) : l.clone());
        copy.region().copyAreaFrom(job.template.region());

        Instance instance = new Instance(copy, slot);
        instance.origins.putAll(job.origins);
        instance.tickets.addAll(job.destTickets);
        instances.add(instance);
        job.phase = Phase.DONE;

        List<Player> players = new ArrayList<>();
        for (UUID id : job.players) {
            if (!waiting.remove(id, job)) continue;
            Player player = Bukkit.getPlayer(id);
            if (player != null) players.add(player);
        }
        if (players.isEmpty()) { // nobody is left: the copy is deleted again shortly
            job.failed.run();
            return;
        }
        try {
            job.ready.accept(copy, players);
        } catch (Throwable t) {
            plugin.getLogger().log(java.util.logging.Level.SEVERE, "Starting a game on " + copy.stadiumName() + " failed", t);
        }
    }

    private void startClear(Job job, Region.Slot slot) {
        job.columns = new Columns(slot.destX(), slot.destZ(), slot.destX() + slot.sizeX() - 1, slot.destZ() + slot.sizeZ() - 1);
        job.phase = Phase.CLEAR;
    }

    /** Sends anyone still in a copy back to where they came from (or the main world's spawn). */
    private void evacuate(Region.Slot slot, Map<UUID, Location> origins) {
        if (world == null) return;
        for (Player player : world.getPlayers()) {
            Location at = player.getLocation();
            if (!nearSlot(slot, at)) continue;
            Location back = origins.get(player.getUniqueId());
            if (back == null || back.getWorld() == null || isStadiumWorld(back.getWorld())) {
                back = Bukkit.getWorlds().get(0).getSpawnLocation();
            }
            player.teleport(back);
        }
    }

    private static boolean nearSlot(Region.Slot slot, Location at) {
        int margin = 64;
        return at.getX() >= slot.destX() - margin && at.getX() < slot.destX() + slot.sizeX() + margin
                && at.getZ() >= slot.destZ() - margin && at.getZ() < slot.destZ() + slot.sizeZ() + margin;
    }

    /** Someone who logged out in a copy that has been deleted since would fall into the void. */
    @EventHandler
    public void onJoin(PlayerJoinEvent event) {
        Player player = event.getPlayer();
        Location at = player.getLocation();
        if (!isStadiumWorld(at.getWorld()) || (Math.abs(at.getX()) < 16 && Math.abs(at.getZ()) < 16)) return;
        if (instances.stream().anyMatch(i -> !i.deleting && nearSlot(i.slot, at))) return;
        player.teleport(Bukkit.getWorlds().get(0).getSpawnLocation());
    }

    @EventHandler
    public void onQuit(PlayerQuitEvent event) {
        stopWaiting(event.getPlayer().getUniqueId());
    }

    private void clearColumn(int x, int z, int minY, int maxY) {
        for (int y = minY; y <= maxY; y++) {
            Block block = world.getBlockAt(x, y, z);
            if (!block.getType().isAir()) block.setType(Material.AIR, false);
        }
    }

    private static boolean copyable(Entity entity) {
        return entity instanceof ArmorStand || entity instanceof ItemFrame || entity instanceof Display
                || entity instanceof Interaction;
    }

    private void removeEntities(Region.Slot slot) {
        BoundingBox box = new BoundingBox(slot.destX(), slot.minY(), slot.destZ(),
                slot.destX() + slot.sizeX(), slot.maxY() + 1, slot.destZ() + slot.sizeZ());
        for (Entity entity : world.getNearbyEntities(box, e -> !(e instanceof Player))) entity.remove();
    }

    /** Loads the chunks of the build and of the spot it is copied to. */
    private void startLoading(Job job) {
        Region.Slot slot = job.slot;
        List<CompletableFuture<?>> futures = new ArrayList<>();
        load(job.srcWorld, slot.minX(), slot.minZ(), slot.maxX(), slot.maxZ(), job.tickets, futures);
        load(world, slot.destX(), slot.destZ(), slot.destX() + slot.sizeX() - 1, slot.destZ() + slot.sizeZ() - 1,
                job.destTickets, futures);
        CompletableFuture.allOf(futures.toArray(new CompletableFuture[0])).whenComplete((ignored, error) ->
                Bukkit.getScheduler().runTask(plugin, () -> {
                    job.loadError = error;
                    job.loadDone = true;
                }));
    }

    private void load(World in, int minX, int minZ, int maxX, int maxZ, List<int[]> tickets,
                      List<CompletableFuture<?>> futures) {
        for (int cx = minX >> 4; cx <= maxX >> 4; cx++) {
            for (int cz = minZ >> 4; cz <= maxZ >> 4; cz++) {
                in.addPluginChunkTicket(cx, cz, plugin);
                tickets.add(new int[] {cx, cz});
                futures.add(in.getChunkAtAsync(cx, cz));
            }
        }
    }

    private void releaseTickets(World in, List<int[]> tickets) {
        if (in == null) return;
        for (int[] chunk : tickets) in.removePluginChunkTicket(chunk[0], chunk[1], plugin);
        tickets.clear();
    }

    /** Copies blocks until the deadline. Returns true once the whole box has been copied. */
    private boolean copySlice(Job job, long deadline) {
        Region.Slot slot = job.slot;
        int dx = slot.offsetX();
        int dz = slot.offsetZ();
        while (job.columns.advance()) {
            Columns c = job.columns;
            if (c.chunkChanged) job.snapshot = job.srcWorld.getChunkAt(c.cx, c.cz).getChunkSnapshot();
            int lx = c.x & 15;
            int lz = c.z & 15;
            for (int y = slot.minY(); y <= slot.maxY(); y++) {
                BlockData data = job.snapshot.getBlockData(lx, y, lz);
                Material type = data.getMaterial();
                if (type.isAir()) continue; // the slot was wiped (or never used), so air needs no copying
                Block target = world.getBlockAt(c.x + dx, y, c.z + dz);
                target.setBlockData(data, false);
                job.blocks++;
                if (isTileEntity(job.srcWorld, type, c.x, y, c.z)) copyTileEntity(job.srcWorld, c.x, y, c.z, target);
            }
            if (System.nanoTime() >= deadline) return false;
        }
        return true;
    }

    /** Chests, signs, skulls, banners... keep their contents and text. Found out once per block type. */
    private boolean isTileEntity(World source, Material type, int x, int y, int z) {
        Boolean cached = tileCache.get(type);
        if (cached == null) {
            cached = source.getBlockAt(x, y, z).getState() instanceof TileState;
            tileCache.put(type, cached);
        }
        return cached;
    }

    private void copyTileEntity(World source, int x, int y, int z, Block target) {
        BlockState state = source.getBlockAt(x, y, z).getState();
        if (!(state instanceof TileState)) return;
        BlockState copy = state.copy(target.getLocation());
        copy.update(true, false);
    }

    /** Armor stands (holograms), item frames, displays and interaction boxes inside the box come along too. */
    private void copyEntitiesOf(Job job) {
        Region.Slot slot = job.slot;
        BoundingBox box = new BoundingBox(slot.minX(), slot.minY(), slot.minZ(),
                slot.maxX() + 1, slot.maxY() + 1, slot.maxZ() + 1);
        int dx = slot.offsetX();
        int dz = slot.offsetZ();
        int copied = 0;
        for (Entity entity : new ArrayList<>(job.srcWorld.getNearbyEntities(box, StadiumWorld::copyable))) {
            try {
                EntitySnapshot snapshot = entity.createSnapshot();
                if (snapshot == null) continue;
                Location at = entity.getLocation();
                snapshot.createEntity(shift(at, world, dx, 0, dz));
                copied++;
            } catch (Throwable t) {
                plugin.getLogger().warning("Could not copy a " + entity.getType() + " of " + job.template.stadiumName()
                        + " to the Stadium World: " + t.getMessage());
            }
        }
    }

    private void fail(Job job, String reason) {
        releaseTickets(job.srcWorld, job.tickets);
        job.phase = Phase.DONE;
        if (job.template == null) {
            plugin.getLogger().warning("Wiping a stadium's place in the Stadium World failed: " + reason + ".");
            if (job.instance != null) job.instance.deleting = false; // tried again later
            return;
        }
        if (job.slot != null && world != null) { // wipe whatever was built
            releaseTickets(world, job.destTickets);
            clearing.add(job.slot);
            wipes.add(new Job(job.slot));
        }
        plugin.getLogger().warning("Generating " + job.template.stadiumName() + " failed: " + reason + ".");
        for (UUID id : job.players) {
            if (!waiting.remove(id, job)) continue;
            Player player = Bukkit.getPlayer(id);
            if (player != null) error(player, "Couldn't generate " + job.template.stadiumName() + ": " + reason + ".");
        }
        job.failed.run();
    }

    // ------------------------------------------------------------------ small helpers

    static Component statusLine(String label, String value) {
        Component line = Component.text(" - " + label + ": ", NamedTextColor.GRAY);
        return value == null
                ? line.append(Component.text("not set", NamedTextColor.RED))
                : line.append(Component.text(value, NamedTextColor.GREEN));
    }

    private static void error(CommandSender who, String message) {
        who.sendMessage(Component.text(message, NamedTextColor.RED));
    }

    // ------------------------------------------------------------------ protecting the copies

    private boolean protectedWorld(World other) {
        return isStadiumWorld(other) && plugin.getConfig().getBoolean("stadium-world.protect", true);
    }

    private boolean mayModify(Player player) {
        return player.hasPermission(PERMISSION_ADMIN);
    }

    @EventHandler(ignoreCancelled = true, priority = EventPriority.HIGH)
    public void onBreak(BlockBreakEvent event) {
        if (protectedWorld(event.getBlock().getWorld()) && !mayModify(event.getPlayer())) event.setCancelled(true);
    }

    @EventHandler(ignoreCancelled = true, priority = EventPriority.HIGH)
    public void onPlace(BlockPlaceEvent event) {
        if (protectedWorld(event.getBlock().getWorld()) && !mayModify(event.getPlayer())) event.setCancelled(true);
    }

    @EventHandler(ignoreCancelled = true, priority = EventPriority.HIGH)
    public void onBucketEmpty(PlayerBucketEmptyEvent event) {
        if (protectedWorld(event.getBlock().getWorld()) && !mayModify(event.getPlayer())) event.setCancelled(true);
    }

    @EventHandler(ignoreCancelled = true, priority = EventPriority.HIGH)
    public void onBucketFill(PlayerBucketFillEvent event) {
        if (protectedWorld(event.getBlock().getWorld()) && !mayModify(event.getPlayer())) event.setCancelled(true);
    }

    @EventHandler(ignoreCancelled = true, priority = EventPriority.HIGH)
    public void onInteractEntity(PlayerInteractEntityEvent event) {
        Entity target = event.getRightClicked();
        if (protectedWorld(target.getWorld()) && (target instanceof Hanging || target instanceof ArmorStand)
                && !mayModify(event.getPlayer())) {
            event.setCancelled(true);
        }
    }

    @EventHandler(ignoreCancelled = true, priority = EventPriority.HIGH)
    public void onArmorStand(PlayerArmorStandManipulateEvent event) {
        if (protectedWorld(event.getRightClicked().getWorld()) && !mayModify(event.getPlayer())) event.setCancelled(true);
    }

    @EventHandler(ignoreCancelled = true, priority = EventPriority.HIGH)
    public void onHit(EntityDamageByEntityEvent event) {
        Entity target = event.getEntity();
        if (!protectedWorld(target.getWorld()) || !(target instanceof Hanging || target instanceof ArmorStand)) return;
        if (event.getDamager() instanceof Player player && mayModify(player)) return;
        event.setCancelled(true);
    }

    @EventHandler(ignoreCancelled = true, priority = EventPriority.HIGH)
    public void onHangingBreak(HangingBreakByEntityEvent event) {
        if (!protectedWorld(event.getEntity().getWorld())) return;
        if (event.getRemover() instanceof Player player && mayModify(player)) return;
        event.setCancelled(true);
    }

    @EventHandler(ignoreCancelled = true, priority = EventPriority.HIGH)
    public void onExplode(EntityExplodeEvent event) {
        if (protectedWorld(event.getEntity().getWorld())) event.blockList().clear();
    }

    @EventHandler(ignoreCancelled = true, priority = EventPriority.HIGH)
    public void onBlockExplode(BlockExplodeEvent event) {
        if (protectedWorld(event.getBlock().getWorld())) event.blockList().clear();
    }

    @EventHandler(ignoreCancelled = true, priority = EventPriority.HIGH)
    public void onNaturalSpawn(CreatureSpawnEvent event) {
        if (isStadiumWorld(event.getLocation().getWorld()) && event.getSpawnReason() == CreatureSpawnEvent.SpawnReason.NATURAL) {
            event.setCancelled(true);
        }
    }
}
