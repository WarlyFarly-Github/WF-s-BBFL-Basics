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
import org.bukkit.plugin.java.JavaPlugin;
import org.bukkit.scheduler.BukkitTask;
import org.bukkit.util.BoundingBox;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Comparator;
import java.util.EnumMap;
import java.util.List;
import java.util.Map;
import java.util.Random;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.function.Predicate;
import java.util.function.Supplier;
import java.util.function.UnaryOperator;

/**
 * The Stadium World: one void world that every stadium of every kind is copied into.
 *
 * <p>A stadium is built anywhere (its "build world") and marked with /stadium stadiumpos1 and stadiumpos2. When it is
 * accepted (or moved by a reviewer or admin) everything inside that box is copied into this world, in a spot of its
 * own that never overlaps another stadium, and all of its points (goals, centre, spawns, bounds...) are shifted to the
 * copy. The original is left where it was; editing the stadium brings its points back to it.</p>
 *
 * <p>Copying runs a few milliseconds per tick, one stadium at a time, so large stadiums never freeze the server.</p>
 */
final class StadiumWorld implements Listener {

    /** Stadiums are placed from this x/z on, which keeps the spawn platform around 0,0 free. */
    private static final int HUB_CLEARANCE = 64;
    /** Stadiums are packed into rows this wide (in blocks) before a new row is started. */
    private static final int ROW_LIMIT = 4096;
    /** Stadiums are always placed at least this many chunks apart, whatever the config says. */
    private static final int MIN_GAP_CHUNKS = 33;
    /** A stadium may be moved only if it is not in use by a game; a waiting move is retried every tick. */
    private static final String PERMISSION_ADMIN = "wfsbbfl.stadium.admin";

    private final JavaPlugin plugin;
    private final World world;
    private final List<Source> sources = new ArrayList<>();
    private final ArrayDeque<Job> queue = new ArrayDeque<>();
    /** Slots of deleted stadiums that are waiting to be wiped: nothing may be placed there yet. */
    private final List<Region.Slot> clearing = new ArrayList<>();
    private final Map<Material, Boolean> tileCache = new EnumMap<>(Material.class);
    private Job current;
    private BukkitTask worker;

    private static final class Source {
        final String kind;
        final Supplier<? extends Collection<? extends WorldStadium>> stadiums;
        Predicate<WorldStadium> inUse = s -> false;

        Source(String kind, Supplier<? extends Collection<? extends WorldStadium>> stadiums) {
            this.kind = kind;
            this.stadiums = stadiums;
        }
    }

    StadiumWorld(JavaPlugin plugin) {
        this.plugin = plugin;
        this.world = createWorld();
        if (world != null) {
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

    /** Lets /stadium pending-style code know which kinds exist and how to list them. */
    void register(String kind, Supplier<? extends Collection<? extends WorldStadium>> stadiums) {
        sources.add(new Source(kind, stadiums));
    }

    /** The stadium world waits to switch a stadium over while this says a game is being played on it. */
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
        if (current != null) releaseTickets(current);
        for (Job job : queue) job.region.busy = false;
        if (current != null) current.region.busy = false;
        queue.clear();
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
        if (r.active) return list; // already copied: its points are in the Stadium World now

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
        if (r.busy) where = "being copied right now";
        else if (r.active) where = "yes, in " + worldName() + " at " + (r.slot.destX()) + ", " + (r.slot.destZ()) + " (x, z)";
        else if (r.slot != null) where = "no (brought back to the build world for editing)";
        else where = "no (not moved yet)";
        lines.add(statusLine("In the Stadium World", where));
        return lines;
    }

    private String worldName() {
        return world == null ? configuredName() : world.getName();
    }

    // ------------------------------------------------------------------ moving stadiums

    /**
     * Queues a copy of the stadium into the Stadium World. Returns why it can't be queued, or null once it is queued.
     * The stadium's points are switched to the copy when it is finished (and not in use by a game).
     */
    String queueMove(WorldStadium stadium, UUID requester, Runnable save) {
        Region r = stadium.region();
        String name = stadium.stadiumName();
        if (world == null) return "The Stadium World doesn't exist (it could not be created, see the server log).";
        if (r.busy) return name + " is already being copied.";
        if (r.active) return name + " is already in the Stadium World.";
        if (!stadium.isConfirmed()) return name + " is still being edited. It has to be confirmed first.";
        List<String> missing = new ArrayList<>(stadium.missingParts());
        missing.addAll(problems(stadium));
        if (!missing.isEmpty()) return name + " isn't ready to move. Still missing: " + String.join(", ", missing) + ".";

        r.busy = true;
        queue.add(new Job(stadium, requester, save));
        startWorker();
        return null;
    }

    /** /xxx move <name>: reviewers and admins copy an (approved) stadium into the Stadium World. */
    void handleMove(Player player, WorldStadium stadium, Runnable save) {
        if (!ArenaReview.isReviewer(player)) {
            error(player, "Only reviewers and admins can move stadiums to the Stadium World.");
            return;
        }
        if (!stadium.isApproved()) {
            error(player, stadium.stadiumName() + " isn't approved yet. Accepting it (/" + stadium.command()
                    + " accept) moves it automatically.");
            return;
        }
        String error = queueMove(stadium, player.getUniqueId(), save);
        if (error != null) {
            error(player, error);
            return;
        }
        player.sendMessage(Component.text("Moving " + stadium.stadiumName() + " to the Stadium World ("
                + stadium.region().volume() + " blocks). You'll be told when it is done.", NamedTextColor.GREEN));
    }

    /** /xxx move all: queues every approved stadium of this kind that is ready and not there yet. */
    void handleMoveAll(Player player, Collection<? extends WorldStadium> all, Runnable save) {
        if (!ArenaReview.isReviewer(player)) {
            error(player, "Only reviewers and admins can move stadiums to the Stadium World.");
            return;
        }
        int queued = 0;
        List<String> noArea = new ArrayList<>();
        List<String> other = new ArrayList<>();
        for (WorldStadium stadium : new ArrayList<>(all)) {
            Region r = stadium.region();
            if (!stadium.isApproved() || r.active || r.busy) continue;
            if (!r.hasPositions()) {
                noArea.add(stadium.stadiumName());
                continue;
            }
            String error = queueMove(stadium, player.getUniqueId(), save);
            if (error == null) queued++;
            else other.add(stadium.stadiumName());
        }
        player.sendMessage(Component.text("Queued " + queued + " stadium" + (queued == 1 ? "" : "s")
                + " to move to the Stadium World, one after the other.", queued > 0 ? NamedTextColor.GREEN : NamedTextColor.YELLOW));
        if (!noArea.isEmpty()) {
            player.sendMessage(Component.text("No stadium area set (use stadiumpos1 and stadiumpos2 on each): "
                    + String.join(", ", noArea), NamedTextColor.YELLOW));
        }
        if (!other.isEmpty()) {
            player.sendMessage(Component.text("Not ready (see /<command> info <name>): " + String.join(", ", other), NamedTextColor.YELLOW));
        }
    }

    /** Called right after a reviewer accepted a stadium: it is moved to the Stadium World straight away. */
    void afterApproval(Player reviewer, WorldStadium stadium, Runnable save) {
        Region r = stadium.region();
        if (r.active || r.busy) return;
        String error = queueMove(stadium, reviewer.getUniqueId(), save);
        if (error != null) {
            reviewer.sendMessage(Component.text("It is approved, but it could not be moved to the Stadium World: " + error
                    + " Fix that, then use /" + stadium.command() + " move " + stadium.stadiumName() + ".", NamedTextColor.RED));
            return;
        }
        reviewer.sendMessage(Component.text("Moving " + stadium.stadiumName() + " to the Stadium World ("
                + r.volume() + " blocks). It stays playable where it is until the copy is finished.", NamedTextColor.GREEN));
    }

    /**
     * Brings a moved stadium's points back to its build world so it can be edited there. The copy stays in the Stadium
     * World until the stadium is moved again. Returns why that isn't possible, or null (also when there is nothing to do).
     */
    String unmove(WorldStadium stadium, Runnable save) {
        Region r = stadium.region();
        if (r.busy) return stadium.stadiumName() + " is being copied to the Stadium World right now. Try again in a moment.";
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

    /** A deleted stadium gives its place back; what was copied there is wiped. */
    void release(WorldStadium stadium) {
        Region r = stadium.region();
        Region.Slot slot = r.slot;
        r.slot = null;
        r.active = false;
        if (slot == null || world == null) return;
        clearing.add(slot);
        queue.add(new Job(slot));
        startWorker();
    }

    private static Location shift(Location l, World to, int dx, int dy, int dz) {
        return new Location(to, l.getX() + dx, l.getY() + dy, l.getZ() + dz, l.getYaw(), l.getPitch());
    }

    // ------------------------------------------------------------------ finding a place

    private static int roundUp16(int value) {
        return (value + 15) / 16 * 16;
    }

    private List<Region.Slot> occupied(WorldStadium exclude) {
        List<Region.Slot> slots = new ArrayList<>();
        for (Source source : sources) {
            for (WorldStadium other : source.stadiums.get()) {
                if (other != exclude && other.region().slot != null) slots.add(other.region().slot);
            }
        }
        slots.addAll(clearing);
        return slots;
    }

    /**
     * The first free spot (lowest z, then lowest x, on a 16 block grid) where a box of this size fits with a gap
     * around it to every other stadium, so stadiums can never overlap or touch. Returns {x, z}, or null if there is none.
     */
    private int[] allocate(int sizeX, int sizeZ, WorldStadium exclude) {
        int gap = gap();
        int w = roundUp16(sizeX);
        int d = roundUp16(sizeZ);
        List<Region.Slot> taken = occupied(exclude);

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

    private enum Phase { START, CLEAR, ALLOCATE, LOAD, COPY, ENTITIES, WAIT, DONE }

    private final class Job {
        final WorldStadium stadium; // null for a job that only wipes a slot
        final Region region;
        final UUID requester;
        final Runnable save;
        Region.Slot clearSlot;
        Region.Slot slot;
        World srcWorld;
        Phase phase = Phase.START;
        Columns columns;
        ChunkSnapshot snapshot;
        final List<int[]> tickets = new ArrayList<>();
        boolean loadStarted;
        boolean loadDone;
        Throwable loadError;
        boolean announcedWait;
        long blocks;

        Job(WorldStadium stadium, UUID requester, Runnable save) {
            this.stadium = stadium;
            this.region = stadium.region();
            this.requester = requester;
            this.save = save;
        }

        Job(Region.Slot clearOnly) {
            this.stadium = null;
            this.region = new Region(); // never used, keeps the field non-null
            this.requester = null;
            this.save = () -> { };
            this.clearSlot = clearOnly;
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
            current = queue.poll();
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
            plugin.getLogger().log(java.util.logging.Level.SEVERE, "Copying a stadium into the Stadium World failed", t);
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
                if (job.stadium == null) {
                    startClear(job, job.clearSlot);
                    return false;
                }
                job.srcWorld = BuildWorldSupport.ensureLoaded(job.region.posWorld);
                if (job.srcWorld == null) {
                    fail(job, "the world " + job.region.posWorld + " isn't loaded");
                    return true;
                }
                if (job.region.slot != null) startClear(job, job.region.slot);
                else job.phase = Phase.ALLOCATE;
            }
            case CLEAR -> {
                Region.Slot slot = job.clearSlot;
                while (job.columns.advance()) {
                    clearColumn(job.columns.x, job.columns.z, slot.minY(), slot.maxY());
                    if (System.nanoTime() >= deadline) return false;
                }
                removeCopiedEntities(slot);
                if (job.stadium == null) {
                    clearing.remove(slot);
                    job.phase = Phase.DONE;
                    return true;
                }
                job.region.slot = null;
                job.phase = Phase.ALLOCATE;
            }
            case ALLOCATE -> {
                Region r = job.region;
                int[] at = allocate(r.sizeX(), r.sizeZ(), job.stadium);
                if (at == null) {
                    fail(job, "there is no room left in the Stadium World");
                    return true;
                }
                job.slot = new Region.Slot(r.posWorld, r.minX(), r.minY(), r.minZ(), r.sizeX(), r.sizeY(), r.sizeZ(), at[0], at[1]);
                r.slot = job.slot; // reserved from now on, and saved in case the server stops halfway
                job.save.run();
                job.phase = Phase.LOAD;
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
                releaseTickets(job);
                job.phase = Phase.WAIT;
            }
            case WAIT -> {
                if (inUse(job.stadium)) {
                    if (!job.announcedWait) {
                        job.announcedWait = true;
                        tell(job.requester, Component.text(job.stadium.stadiumName() + " is copied. It will switch over as soon as "
                                + "the game being played on it is over.", NamedTextColor.YELLOW));
                    }
                    return false;
                }
                flip(job);
                job.phase = Phase.DONE;
                return true;
            }
            default -> {
                return true;
            }
        }
        return false;
    }

    private void startClear(Job job, Region.Slot slot) {
        job.clearSlot = slot;
        job.columns = new Columns(slot.destX(), slot.destZ(), slot.destX() + slot.sizeX() - 1, slot.destZ() + slot.sizeZ() - 1);
        job.phase = Phase.CLEAR;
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

    private void removeCopiedEntities(Region.Slot slot) {
        BoundingBox box = new BoundingBox(slot.destX(), slot.minY(), slot.destZ(),
                slot.destX() + slot.sizeX(), slot.maxY() + 1, slot.destZ() + slot.sizeZ());
        for (Entity entity : world.getNearbyEntities(box, StadiumWorld::copyable)) entity.remove();
    }

    private void startLoading(Job job) {
        Region.Slot slot = job.slot;
        List<CompletableFuture<?>> futures = new ArrayList<>();
        for (int cx = slot.minX() >> 4; cx <= slot.maxX() >> 4; cx++) {
            for (int cz = slot.minZ() >> 4; cz <= slot.maxZ() >> 4; cz++) {
                job.srcWorld.addPluginChunkTicket(cx, cz, plugin);
                job.tickets.add(new int[] {cx, cz});
                futures.add(job.srcWorld.getChunkAtAsync(cx, cz));
            }
        }
        CompletableFuture.allOf(futures.toArray(new CompletableFuture[0])).whenComplete((ignored, error) ->
                Bukkit.getScheduler().runTask(plugin, () -> {
                    job.loadError = error;
                    job.loadDone = true;
                }));
    }

    private void releaseTickets(Job job) {
        if (job.srcWorld == null) return;
        for (int[] chunk : job.tickets) job.srcWorld.removePluginChunkTicket(chunk[0], chunk[1], plugin);
        job.tickets.clear();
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
                plugin.getLogger().warning("Could not copy a " + entity.getType() + " of " + job.stadium.stadiumName()
                        + " to the Stadium World: " + t.getMessage());
            }
        }
        if (copied > 0) plugin.getLogger().info("Copied " + copied + " decoration(s) of " + job.stadium.stadiumName() + ".");
    }

    /** Switches every point of the stadium over to the copy, and tells everyone concerned. */
    private void flip(Job job) {
        Region.Slot slot = job.slot;
        int dx = slot.offsetX();
        int dz = slot.offsetZ();
        String from = slot.world();
        job.stadium.relocate(l -> l.getWorld() != null && l.getWorld().getName().equals(from) ? shift(l, world, dx, 0, dz) : l);
        job.region.active = true;
        job.region.busy = false;
        job.save.run();

        Component done = Component.text(job.stadium.stadiumName() + " is now in the Stadium World (" + job.blocks + " blocks copied).",
                NamedTextColor.GREEN);
        tell(job.requester, done);
        UUID owner = job.stadium.ownerId();
        if (owner != null && !owner.equals(job.requester)) {
            tell(owner, Component.text("Your " + job.stadium.kind() + " stadium " + job.stadium.stadiumName()
                    + " now lives in the Stadium World. Your original build is untouched; use /" + job.stadium.command()
                    + " edit " + job.stadium.stadiumName() + " to change it.", NamedTextColor.GREEN));
        }
        plugin.getLogger().info(job.stadium.kind() + " stadium " + job.stadium.stadiumName() + " moved to the Stadium World ("
                + job.blocks + " blocks).");
    }

    private void fail(Job job, String reason) {
        releaseTickets(job);
        job.phase = Phase.DONE;
        if (job.stadium == null) {
            clearing.remove(job.clearSlot);
            plugin.getLogger().warning("Wiping a stadium's place in the Stadium World failed: " + reason + ".");
            return;
        }
        job.region.busy = false;
        plugin.getLogger().warning("Moving " + job.stadium.stadiumName() + " to the Stadium World failed: " + reason + ".");
        tell(job.requester, Component.text("Moving " + job.stadium.stadiumName() + " to the Stadium World failed: " + reason
                + ". It stays where it was; try /" + job.stadium.command() + " move " + job.stadium.stadiumName() + " again.",
                NamedTextColor.RED));
    }

    private void tell(UUID who, Component message) {
        if (who == null) {
            Bukkit.getConsoleSender().sendMessage(message);
            return;
        }
        Player player = Bukkit.getPlayer(who);
        if (player != null) player.sendMessage(message);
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
