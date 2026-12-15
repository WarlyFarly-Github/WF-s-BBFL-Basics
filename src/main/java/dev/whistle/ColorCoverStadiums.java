package dev.whistle;

import net.kyori.adventure.text.Component;
import net.kyori.adventure.text.format.NamedTextColor;
import org.bukkit.Bukkit;
import org.bukkit.Color;
import org.bukkit.Location;
import org.bukkit.Particle;
import org.bukkit.command.Command;
import org.bukkit.command.CommandExecutor;
import org.bukkit.command.CommandSender;
import org.bukkit.command.TabCompleter;
import org.bukkit.configuration.ConfigurationSection;
import org.bukkit.configuration.file.YamlConfiguration;
import org.bukkit.entity.Player;
import org.bukkit.plugin.java.JavaPlugin;

import java.io.File;
import java.io.IOException;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

/** /ccstadium (operators only): makes and edits Color Cover arenas, saved in colorcoverstadiums.yml. */
final class ColorCoverStadiums implements CommandExecutor, TabCompleter {

    private static final List<String> SUBCOMMANDS =
            List.of("create", "delete", "list", "info", "setspawn", "bounds", "edit", "confirm", "stadiumpos1", "stadiumpos2", "submit", "approve", "accept", "reject", "pending", "move");
    private static final List<String> BOUNDS_ACTIONS = List.of("addpoint", "removepoint", "setpoint", "clear");
    private static final List<String> TEAMS = List.of("red", "blue");
    private static final double VIEW_DISTANCE = 64;

    private final JavaPlugin plugin;
    private final File file;
    private final ArenaReview reviews;
    private final StadiumWorld stadiumWorld;
    private static final List<String> REVIEW_SUBCOMMANDS = List.of("approve", "accept", "reject", "pending", "info", "list", "move", "stadiumpos1", "stadiumpos2");
    private final Map<String, ColorCoverStadium> stadiums = new LinkedHashMap<>();
    private final Map<UUID, String> lastEdited = new HashMap<>();

    ColorCoverStadiums(JavaPlugin plugin, StadiumWorld stadiumWorld) {
        this.plugin = plugin;
        this.stadiumWorld = stadiumWorld;
        this.file = new File(plugin.getDataFolder(), "colorcoverstadiums.yml");
        this.reviews = new ArenaReview(plugin, "Color Cover", "ccstadium");
        load();
        stadiumWorld.register("Color Cover", stadiums::values);
        Bukkit.getScheduler().runTaskTimer(plugin, this::showParticles, 20L, 10L);
    }

    ColorCoverStadium get(String name) {
        return name == null ? null : stadiums.get(name.toLowerCase());
    }

    List<ColorCoverStadium> all() {
        return new ArrayList<>(stadiums.values());
    }

    // ------------------------------------------------------------------ command

    @Override
    public boolean onCommand(CommandSender sender, Command command, String label, String[] args) {
        if (!(sender instanceof Player player)) {
            sender.sendMessage(Component.text("Only players can use this command.", NamedTextColor.RED));
            return true;
        }
        boolean reviewing = args.length > 0 && ArenaReview.isReviewer(player) && REVIEW_SUBCOMMANDS.contains(args[0].toLowerCase());
        if (!player.hasPermission("wfsbbfl.ccstadium") && !reviewing) {
            error(player, "Only operators can use /ccstadium.");
            return true;
        }
        if (args.length == 0 || !SUBCOMMANDS.contains(args[0].toLowerCase())) {
            error(player, "Usage: /ccstadium <create|delete|list|info|setspawn|bounds|edit|confirm|stadiumpos1|stadiumpos2|submit|approve|accept|reject|pending|move> ...");
            return true;
        }
        switch (args[0].toLowerCase()) {
            case "create" -> create(player, args);
            case "delete" -> delete(player, args);
            case "list" -> list(player);
            case "info" -> info(player, args);
            case "setspawn" -> setSpawn(player, args);
            case "bounds" -> bounds(player, args);
            case "edit" -> edit(player, args);
            case "confirm" -> confirm(player, args);
            case "submit" -> submit(player, args);
            case "approve" -> approve(player, args);
            case "reject" -> reject(player, args);
            case "pending" -> pending(player);
            case "stadiumpos1" -> setStadiumPos(player, args, 1);
            case "stadiumpos2" -> setStadiumPos(player, args, 2);
            case "accept" -> approve(player, args);
            case "move" -> move(player, args);
            default -> { }
        }
        return true;
    }

    private void create(Player player, String[] args) {
        if (args.length != 2) {
            error(player, "Usage: /ccstadium create <name>");
            return;
        }
        if (!args[1].matches("[A-Za-z0-9_-]{1,24}")) {
            error(player, "Names can use letters, numbers, - and _ (up to 24 characters).");
            return;
        }
        if (get(args[1]) != null) {
            error(player, "A Color Cover stadium called " + args[1] + " already exists.");
            return;
        }
        ColorCoverStadium stadium = new ColorCoverStadium(args[1]);
        stadiums.put(args[1].toLowerCase(), stadium);
        stadium.review.owner = player.getUniqueId();
        startEditing(player, stadium);
        save();
        player.sendMessage(Component.text("Created Color Cover stadium " + stadium.name + ". Stand on the floor at each corner "
                + "and use /ccstadium bounds " + stadium.name + " addpoint (at least 3 points, in order around the edge). "
                + "Then stand where each team starts and use /ccstadium setspawn " + stadium.name + " <red|blue>. "
                + "Use /ccstadium confirm " + stadium.name + " when you are done.", NamedTextColor.GREEN));
        player.sendMessage(Component.text("You also have to mark the area to copy to the Stadium World: stand in two opposite corners "
                + "of a box around everything and use /ccstadium stadiumpos1 " + stadium.name + " and /ccstadium stadiumpos2 "
                + stadium.name + ".", NamedTextColor.YELLOW));
    }

    private void delete(Player player, String[] args) {
        ColorCoverStadium stadium = named(player, args, "delete");
        if (stadium == null) return;
        if (stadium.region.busy) {
            error(player, stadium.name + " is being copied to the Stadium World right now. Try again in a moment.");
            return;
        }
        stadiums.remove(stadium.name.toLowerCase());
        stadiumWorld.release(stadium); // its place in the Stadium World is wiped and can be used again
        lastEdited.values().removeIf(name -> name.equalsIgnoreCase(stadium.name));
        save();
        player.sendMessage(Component.text("Deleted Color Cover stadium " + stadium.name + ".", NamedTextColor.YELLOW));
    }

    private void list(Player player) {
        if (stadiums.isEmpty()) {
            player.sendMessage(Component.text("There are no Color Cover stadiums yet. Use /ccstadium create <name>.",
                    NamedTextColor.YELLOW));
            return;
        }
        player.sendMessage(Component.text("Color Cover stadiums:", NamedTextColor.GOLD));
        for (ColorCoverStadium stadium : stadiums.values()) {
            player.sendMessage(Component.text(" - " + stadium.name + (stadium.isComplete() ? "" : " (unfinished)") + (stadium.isApproved() ? "" : " [" + stadium.review.status.label + "]"),
                    stadium.isComplete() ? NamedTextColor.GREEN : NamedTextColor.RED));
        }
    }

    private void info(Player player, String[] args) {
        ColorCoverStadium stadium = named(player, args, "info");
        if (stadium == null) return;
        player.sendMessage(Component.text("Color Cover stadium " + stadium.name, NamedTextColor.GOLD));
        line(player, "Review", stadium.review.status.label
                + (stadium.review.reviewerName != null && stadium.isApproved() ? " by " + stadium.review.reviewerName : ""));
        if (stadium.review.status == Stadium.Approval.REJECTED && stadium.review.note != null) {
            line(player, "Reviewer's note", stadium.review.note);
        }
        line(player, "Red spawn", stadium.redSpawn == null ? null : describe(stadium.redSpawn));
        line(player, "Blue spawn", stadium.blueSpawn == null ? null : describe(stadium.blueSpawn));
        player.sendMessage(Component.text(" - Bounds: ", NamedTextColor.GRAY).append(stadium.bounds.isEmpty()
                ? Component.text("not set", NamedTextColor.RED)
                : Component.text(stadium.bounds.size() + " points" + (stadium.hasBounds()
                                ? " (" + stadium.boxWidth() + " x " + stadium.boxDepth() + " blocks across)" : " (needs at least 3)"),
                        stadium.hasBounds() ? NamedTextColor.GREEN : NamedTextColor.RED)));
        for (Component areaLine : stadiumWorld.infoLines(stadium)) player.sendMessage(areaLine);
        List<String> missing = stadium.missingParts();
        line(player, "Status", stadium.confirmed ? "confirmed (locked)" : "editing (particles shown)");
        line(player, "Ready to play", missing.isEmpty() ? "yes" : null);
        if (!missing.isEmpty()) {
            player.sendMessage(Component.text("Still needed: " + String.join(", ", missing), NamedTextColor.RED));
        }
    }

    /** /ccstadium setspawn <stadium> <red|blue>: the block you stand on is where that team starts. */
    private void setSpawn(Player player, String[] args) {
        if (args.length != 3 || !TEAMS.contains(args[2].toLowerCase())) {
            error(player, "Usage: /ccstadium setspawn <stadium> <red|blue>");
            return;
        }
        ColorCoverStadium stadium = named(player, args, "setspawn");
        if (stadium == null || !requireEditable(player, stadium)) return;
        Location spot = player.getLocation().getBlock().getLocation();
        boolean red = args[2].equalsIgnoreCase("red");
        if (red) stadium.redSpawn = spot;
        else stadium.blueSpawn = spot;
        save();
        player.sendMessage(Component.text((red ? "Red" : "Blue") + " spawn of " + stadium.name + " set to " + describe(spot)
                + ". Stand on the floor: its height is what gets painted. The team lines up across this point.",
                red ? NamedTextColor.RED : NamedTextColor.BLUE));
        warnIfSpawnsOutside(player, stadium);
    }

    /**
     * /ccstadium bounds <stadium> <addpoint | removepoint [number] | setpoint <number> | clear>: the polygon that is the
     * arena. Stand on the floor where each point should go.
     */
    private void bounds(Player player, String[] args) {
        String usage = "Usage: /ccstadium bounds <stadium> <addpoint | removepoint [number] | setpoint <number> | clear>";
        if (args.length < 3) {
            error(player, usage);
            return;
        }
        ColorCoverStadium stadium = named(player, args, "bounds");
        if (stadium == null || !requireEditable(player, stadium)) return;

        Location here = player.getLocation().getBlock().getLocation();
        List<Location> points = stadium.bounds;
        switch (args[2].toLowerCase()) {
            case "addpoint" -> {
                if (points.size() >= ColorCoverStadium.MAX_BOUNDS_POINTS) {
                    error(player, "At most " + ColorCoverStadium.MAX_BOUNDS_POINTS + " bounds points.");
                    return;
                }
                if (!points.isEmpty() && !points.get(0).getWorld().equals(here.getWorld())) {
                    error(player, "Bounds points must all be in the same world.");
                    return;
                }
                points.add(here);
                save();
                player.sendMessage(Component.text("Added bounds point " + points.size() + " to " + stadium.name + " at "
                        + describe(here) + (points.size() < ColorCoverStadium.MIN_POINTS ? " (needs at least 3)." : "."),
                        NamedTextColor.GREEN));
                warnIfSpawnsOutside(player, stadium);
            }
            case "removepoint" -> {
                if (points.isEmpty()) {
                    error(player, stadium.name + " has no bounds points to remove.");
                    return;
                }
                int index = points.size() - 1; // the last point unless a number is given
                if (args.length > 3) {
                    index = parsePoint(player, args[3], points.size());
                    if (index < 0) return;
                }
                points.remove(index);
                save();
                player.sendMessage(Component.text("Removed bounds point " + (index + 1) + " from " + stadium.name + ". "
                        + points.size() + " left" + (points.size() < ColorCoverStadium.MIN_POINTS ? " (needs at least 3)"
                        : " (the points after it moved down one number)") + ".", NamedTextColor.YELLOW));
                warnIfSpawnsOutside(player, stadium);
            }
            case "setpoint" -> {
                if (args.length < 4) {
                    error(player, "Usage: /ccstadium bounds <stadium> setpoint <number>  (stand where the point should go)");
                    return;
                }
                int index = parsePoint(player, args[3], points.size());
                if (index < 0) return;
                if (points.size() > 1 && !points.get(index == 0 ? 1 : 0).getWorld().equals(here.getWorld())) {
                    error(player, "Bounds points must all be in the same world.");
                    return;
                }
                points.set(index, here);
                save();
                player.sendMessage(Component.text("Moved bounds point " + (index + 1) + " of " + stadium.name + " to "
                        + describe(here) + ".", NamedTextColor.GREEN));
                warnIfSpawnsOutside(player, stadium);
            }
            case "clear" -> {
                points.clear();
                save();
                player.sendMessage(Component.text("Cleared the bounds of " + stadium.name + ".", NamedTextColor.YELLOW));
            }
            default -> error(player, usage);
        }
    }

    /** Turns "3" into the list index 2, or explains the problem and returns -1. */
    private int parsePoint(Player player, String text, int size) {
        int number;
        try {
            number = Integer.parseInt(text);
        } catch (NumberFormatException e) {
            number = -1;
        }
        if (number < 1 || number > size) {
            error(player, size == 0 ? "There are no bounds points yet." : "The point must be between 1 and " + size + ".");
            return -1;
        }
        return number - 1;
    }

    /** Both teams start inside the arena, so the spawns have to be inside the bounds. */
    private void warnIfSpawnsOutside(Player player, ColorCoverStadium stadium) {
        if (!stadium.hasBounds()) return;
        for (Match.Team team : Match.Team.values()) {
            Location spawn = stadium.spawnOf(team);
            if (spawn == null || spawn.getWorld() == null) continue;
            if (!stadium.boundsContain(ColorCoverStadium.centreOf(spawn))) {
                player.sendMessage(Component.text("Warning: the " + team.label.toLowerCase() + " spawn of " + stadium.name
                        + " is outside these bounds. Move the points or use /ccstadium setspawn.", NamedTextColor.GOLD));
            }
        }
    }

    /** Refuses (and explains) if the arena is confirmed; otherwise remembers it as the one being worked on. */
    private boolean requireEditable(Player player, ColorCoverStadium stadium) {
        if (stadium.region.busy) {
            error(player, stadium.name + " is being copied to the Stadium World right now. Try again in a moment.");
            return false;
        }
        if (stadium.confirmed || stadium.region.active) {
            error(player, stadium.name + " is confirmed and locked. Use /ccstadium edit " + stadium.name + " to change it.");
            return false;
        }
        startEditing(player, stadium);
        reviews.reset(stadium.review); // safety net: changing an approved stadium sends it back for review
        return true;
    }

    /** Makes this the arena the player is editing; the one they were editing before is locked. */
    private void startEditing(Player player, ColorCoverStadium stadium) {
        String previousName = lastEdited.put(player.getUniqueId(), stadium.name.toLowerCase());
        if (previousName != null && !previousName.equalsIgnoreCase(stadium.name)) {
            ColorCoverStadium previous = stadiums.get(previousName);
            if (previous != null && !previous.confirmed) {
                previous.confirmed = true;
                save();
            }
        }
    }

    /** /ccstadium confirm [name]: locks the arena and hides its particles. It must be finished. */
    private void confirm(Player player, String[] args) {
        ColorCoverStadium stadium = namedOrLast(player, args, "confirm");
        if (stadium == null) return;
        if (stadium.confirmed) {
            error(player, stadium.name + " is already confirmed.");
            return;
        }
        List<String> missing = needed(stadium);
        if (!missing.isEmpty()) {
            error(player, stadium.name + " isn't finished yet. Still missing: " + String.join(", ", missing) + ".");
            return;
        }
        stadium.confirmed = true;
        save();
        player.sendMessage(Component.text("Confirmed " + stadium.name + ". The particles are gone and it is locked. "
                + "Use /ccstadium edit " + stadium.name + " to change it again.", NamedTextColor.GREEN));
        player.sendMessage(Component.text("Try it out with /testmatch colorcover " + stadium.name + ". When you're happy with it, use /ccstadium submit "
                + stadium.name + " so a reviewer can approve it for everyone.", NamedTextColor.YELLOW));
    }

    /** /ccstadium edit [name]: unlocks the arena and brings the particles back. */
    private void edit(Player player, String[] args) {
        ColorCoverStadium stadium = namedOrLast(player, args, "edit");
        if (stadium == null) return;
        if (!stadium.confirmed && stadium.name.equalsIgnoreCase(lastEdited.get(player.getUniqueId()))) {
            error(player, "You are already editing " + stadium.name + ".");
            return;
        }
        boolean wasMoved = stadium.region.active;
        String cannotReturn = stadiumWorld.unmove(stadium, this::save); // its points go back to the build world
        if (cannotReturn != null) {
            error(player, cannotReturn);
            return;
        }
        startEditing(player, stadium); // locks whatever this player was editing before
        boolean wasReviewed = stadium.review.status != Stadium.Approval.DRAFT;
        stadium.confirmed = false;
        reviews.reset(stadium.review);
        save();
        player.sendMessage(Component.text("Editing " + stadium.name + ". The particles are back; use /ccstadium confirm "
                + "when you are done.", NamedTextColor.GREEN));
        if (wasMoved) {
            player.sendMessage(Component.text("It was in the Stadium World. Its points are back in the world you built it in; edit your "
                    + "original build there. When it is accepted again it is copied to the Stadium World again, replacing the old copy.",
                    NamedTextColor.YELLOW));
        }
        if (wasReviewed) {
            player.sendMessage(Component.text(stadium.name + " is no longer approved and can't be used in games until you "
                    + "/ccstadium confirm and /ccstadium submit it again. You can still try it with /testmatch colorcover " + stadium.name + ".",
                    NamedTextColor.YELLOW));
        }
    }

    /** The named arena, or the one this player last worked on if no name is given. */
    private ColorCoverStadium namedOrLast(Player player, String[] args, String sub) {
        if (args.length >= 2) {
            ColorCoverStadium stadium = get(args[1]);
            if (stadium == null) error(player, "No Color Cover stadium called " + args[1] + ".");
            return stadium;
        }
        String last = lastEdited.get(player.getUniqueId());
        ColorCoverStadium stadium = last == null ? null : stadiums.get(last);
        if (stadium == null) error(player, "Name a stadium: /ccstadium " + sub + " <stadium>");
        return stadium;
    }

    private ColorCoverStadium named(Player player, String[] args, String sub) {
        if (args.length < 2) {
            error(player, "Usage: /ccstadium " + sub + " <stadium> ...");
            return null;
        }
        ColorCoverStadium stadium = get(args[1]);
        if (stadium == null) error(player, "No Color Cover stadium called " + args[1] + ".");
        return stadium;
    }

    private void line(Player player, String label, String value) {
        player.sendMessage(Component.text(" - " + label + ": ", NamedTextColor.GRAY)
                .append(value == null ? Component.text("not set", NamedTextColor.RED)
                        : Component.text(value, NamedTextColor.GREEN)));
    }

    private String describe(Location l) {
        return l.getBlockX() + ", " + l.getBlockY() + ", " + l.getBlockZ();
    }

    // ------------------------------------------------------------------ review (approval) and testing

    /** /ccstadium submit [name]: asks the reviewers to look at a finished, confirmed stadium. */
    private void submit(Player player, String[] args) {
        ColorCoverStadium stadium = namedOrLast(player, args, "submit");
        if (stadium == null) return;
        reviews.submit(player, stadium.name, stadium.review, stadium.confirmed, needed(stadium), this::save);
    }

    /** /ccstadium approve <name>: lets everyone play it. */
    private void approve(Player player, String[] args) {
        ColorCoverStadium stadium = named(player, args, "approve");
        if (stadium == null) return;
        boolean wasApproved = stadium.isApproved();
        reviews.approve(player, stadium.name, stadium.review, stadium.confirmed, needed(stadium), this::save);
        // An accepted stadium always lives in the Stadium World: copy it there now.
        if (!wasApproved && stadium.isApproved()) stadiumWorld.afterApproval(player, stadium, this::save);
    }

    /** /ccstadium reject <name> [reason]: sends it back (also takes an approved stadium out of games). */
    private void reject(Player player, String[] args) {
        ColorCoverStadium stadium = named(player, args, "reject");
        if (stadium == null) return;
        reviews.reject(player, stadium.name, stadium.review, reviews.reviewParseNote(args), this::save);
    }

    /** /ccstadium pending: the stadiums of this type waiting for a reviewer. */
    private void pending(Player player) {
        if (!ArenaReview.isReviewer(player)) {
            error(player, "Only stadium reviewers can do that.");
            return;
        }
        List<String> names = pendingNames();
        if (names.isEmpty()) {
            player.sendMessage(Component.text("No Color Cover stadiums are waiting for review.", NamedTextColor.YELLOW));
            return;
        }
        player.sendMessage(Component.text("Color Cover stadiums waiting for review:", NamedTextColor.GOLD));
        for (String name : names) {
            player.sendMessage(Component.text(" - " + name + "  (/testmatch colorcover " + name + ", then /ccstadium approve or reject)",
                    NamedTextColor.WHITE));
        }
    }

    /** Names of the stadiums waiting for review (for /stadium pending). */
    List<String> pendingNames() {
        return stadiums.values().stream().filter(s -> s.review.status == Stadium.Approval.PENDING).map(s -> s.name).toList();
    }

    /** Who may run /testmatch colorcover on a stadium: its creator, anyone allowed to edit these, and reviewers. */
    boolean canTest(Player player, ColorCoverStadium stadium) {
        return reviews.canTest(player, stadium.review.owner, "wfsbbfl.ccstadium");
    }

    // ------------------------------------------------------------------ the Stadium World

    /** Everything still needed before confirming, submitting or accepting: the stadium itself and its stadium area. */
    private List<String> needed(ColorCoverStadium stadium) {
        List<String> missing = new ArrayList<>(stadium.missingParts());
        missing.addAll(stadiumWorld.problems(stadium));
        return missing;
    }

    /** /ccstadium stadiumpos1|stadiumpos2 [name]: one corner of the box that is copied to the Stadium World. */
    private void setStadiumPos(Player player, String[] args, int which) {
        ColorCoverStadium stadium = namedOrLast(player, args, "stadiumpos" + which);
        if (stadium == null) return;
        stadiumWorld.setPos(player, stadium, which, this::save);
    }

    /** /ccstadium move <name|all>: reviewers and admins copy approved stadiums into the Stadium World. */
    private void move(Player player, String[] args) {
        if (args.length >= 2 && args[1].equalsIgnoreCase("all")) {
            stadiumWorld.handleMoveAll(player, stadiums.values(), this::save);
            return;
        }
        ColorCoverStadium stadium = named(player, args, "move");
        if (stadium == null) return;
        stadiumWorld.handleMove(player, stadium, this::save);
    }

    private void error(Player player, String message) {
        player.sendMessage(Component.text(message, NamedTextColor.RED));
    }

    @Override
    public List<String> onTabComplete(CommandSender sender, Command command, String alias, String[] args) {
        if (!sender.hasPermission("wfsbbfl.ccstadium") && !(sender instanceof Player reviewer && ArenaReview.isReviewer(reviewer))) return List.of();
        String prefix = args[args.length - 1].toLowerCase();
        List<String> options = new ArrayList<>();
        if (args.length == 1) options.addAll(SUBCOMMANDS);
        else if (args.length == 2 && !args[0].equalsIgnoreCase("create") && !args[0].equalsIgnoreCase("list")) {
            stadiums.values().forEach(s -> options.add(s.name));
            if (args[0].equalsIgnoreCase("move")) options.add("all");
        } else if (args.length == 3 && args[0].equalsIgnoreCase("bounds")) {
            options.addAll(BOUNDS_ACTIONS);
        } else if (args.length == 3 && args[0].equalsIgnoreCase("setspawn")) {
            options.addAll(TEAMS);
        } else if (args.length == 4 && args[0].equalsIgnoreCase("bounds")
                && (args[2].equalsIgnoreCase("removepoint") || args[2].equalsIgnoreCase("setpoint"))) {
            ColorCoverStadium target = get(args[1]);
            if (target != null) for (int i = 1; i <= target.bounds.size(); i++) options.add(String.valueOf(i));
        }
        return options.stream().filter(o -> o.toLowerCase().startsWith(prefix)).toList();
    }

    // ------------------------------------------------------------------ particles (only for the op editing it)

    private void showParticles() {
        for (Player viewer : Bukkit.getOnlinePlayers()) {
            String name = lastEdited.get(viewer.getUniqueId());
            if (name == null || !viewer.hasPermission("wfsbbfl.ccstadium")) continue;
            ColorCoverStadium stadium = stadiums.get(name);
            if (stadium == null || stadium.confirmed) continue;

            // A pillar on each team's spawn.
            pillar(viewer, stadium.redSpawn, new Particle.DustOptions(Color.RED, 1.4f));
            pillar(viewer, stadium.blueSpawn, new Particle.DustOptions(Color.BLUE, 1.4f));

            // The bounds: an upright marker at each point and lines between them in order (closing the shape).
            Particle.DustOptions aqua = new Particle.DustOptions(Color.AQUA, 1.2f);
            int n = stadium.bounds.size();
            for (int i = 0; i < n; i++) {
                Location a = stadium.bounds.get(i);
                if (!a.getWorld().equals(viewer.getWorld())) break;
                double ax = a.getBlockX() + 0.5;
                double az = a.getBlockZ() + 0.5;
                double y = a.getBlockY() + 0.1;
                line(viewer, aqua, ax, y, az, ax, y + 2, az);
                if (n > 1) {
                    Location b = stadium.bounds.get((i + 1) % n);
                    line(viewer, aqua, ax, y, az, b.getBlockX() + 0.5, b.getBlockY() + 0.1, b.getBlockZ() + 0.5);
                }
            }
        }
    }

    private void pillar(Player viewer, Location spawn, Particle.DustOptions dust) {
        if (spawn == null || spawn.getWorld() == null || !spawn.getWorld().equals(viewer.getWorld())) return;
        double x = spawn.getBlockX() + 0.5;
        double z = spawn.getBlockZ() + 0.5;
        double dx = x - viewer.getLocation().getX();
        double dz = z - viewer.getLocation().getZ();
        if (dx * dx + dz * dz > VIEW_DISTANCE * VIEW_DISTANCE) return;
        line(viewer, dust, x, spawn.getBlockY(), z, x, spawn.getBlockY() + 3, z);
    }

    private void line(Player viewer, Particle.DustOptions dust, double x1, double y1, double z1,
                      double x2, double y2, double z2) {
        double length = Math.sqrt((x2 - x1) * (x2 - x1) + (y2 - y1) * (y2 - y1) + (z2 - z1) * (z2 - z1));
        int steps = (int) Math.max(1, Math.min(80, Math.ceil(length / 0.5)));
        for (int i = 0; i <= steps; i++) {
            double t = (double) i / steps;
            viewer.spawnParticle(Particle.DUST, x1 + (x2 - x1) * t, y1 + (y2 - y1) * t, z1 + (z2 - z1) * t, 1, 0, 0, 0, 0, dust);
        }
    }

    // ------------------------------------------------------------------ saving

    private void save() {
        YamlConfiguration yaml = new YamlConfiguration();
        for (ColorCoverStadium stadium : stadiums.values()) {
            String path = "stadiums." + stadium.name.toLowerCase();
            yaml.set(path + ".name", stadium.name);
            if (stadium.redSpawn != null) yaml.set(path + ".redSpawn", stadium.redSpawn);
            if (stadium.blueSpawn != null) yaml.set(path + ".blueSpawn", stadium.blueSpawn);
            for (int i = 0; i < stadium.bounds.size(); i++) yaml.set(path + ".bounds." + (i + 1), stadium.bounds.get(i));
            yaml.set(path + ".confirmed", stadium.confirmed);
            stadium.review.write(yaml, path);
            stadium.region.write(yaml, path);
        }
        try {
            plugin.getDataFolder().mkdirs();
            yaml.save(file);
        } catch (IOException e) {
            plugin.getLogger().warning("Could not save colorcoverstadiums.yml: " + e.getMessage());
        }
    }

    private void load() {
        if (!file.exists()) return;
        BuildWorldSupport.preload(plugin.getLogger(), file); // BuildWorld worlds may not be loaded yet
        YamlConfiguration yaml = YamlConfiguration.loadConfiguration(file);
        ConfigurationSection section = yaml.getConfigurationSection("stadiums");
        if (section == null) return;
        for (String key : section.getKeys(false)) {
            String path = "stadiums." + key;
            String name = yaml.getString(path + ".name", key);
            ColorCoverStadium stadium = new ColorCoverStadium(name);
            stadium.redSpawn = yaml.getLocation(path + ".redSpawn");
            stadium.blueSpawn = yaml.getLocation(path + ".blueSpawn");
            for (int i = 1; i <= ColorCoverStadium.MAX_BOUNDS_POINTS; i++) {
                Location point = yaml.getLocation(path + ".bounds." + i);
                if (point == null) break;
                stadium.bounds.add(point);
            }
            stadium.confirmed = yaml.getBoolean(path + ".confirmed", true);
            stadium.review.read(yaml, path);
            stadium.region.read(yaml, path);
            stadiums.put(name.toLowerCase(), stadium);
        }
    }
}
