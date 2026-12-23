package dev.whistle;

import dev.whistle.Match.Team;
import net.kyori.adventure.text.Component;
import net.kyori.adventure.text.event.ClickEvent;
import net.kyori.adventure.text.event.HoverEvent;
import net.kyori.adventure.text.format.NamedTextColor;
import net.kyori.adventure.text.format.TextDecoration;
import org.bukkit.Bukkit;
import org.bukkit.Color;
import org.bukkit.Location;
import org.bukkit.Material;
import org.bukkit.Particle;
import org.bukkit.World;
import org.bukkit.command.Command;
import org.bukkit.command.CommandExecutor;
import org.bukkit.command.CommandSender;
import org.bukkit.command.TabCompleter;
import org.bukkit.configuration.ConfigurationSection;
import org.bukkit.configuration.file.YamlConfiguration;
import org.bukkit.entity.Player;
import org.bukkit.event.EventHandler;
import org.bukkit.event.Listener;
import org.bukkit.event.player.PlayerJoinEvent;
import org.bukkit.plugin.java.JavaPlugin;

import java.io.File;
import java.io.IOException;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.function.Supplier;
import java.util.logging.Level;
import java.util.regex.Pattern;

/** Handles /stadium and saves stadiums to plugins/WFs_BBFL_Basics/stadiums.yml. */
final class StadiumManager implements CommandExecutor, TabCompleter, Listener {

    private static final Pattern VALID_NAME = Pattern.compile("[A-Za-z0-9_-]{1,32}");
    private static final List<String> SUBCOMMANDS =
            List.of("create", "delete", "list", "info", "setcentre", "setstands", "setgoal", "goalheight", "block", "confirm", "edit", "invite", "uninvite", "claim", "builder", "bounds", "setpos1", "setpos2", "setpos3", "setpos4", "setpos5",
                    "stadiumpos1", "stadiumpos2", "stadiumposfawe", "submit", "approve", "accept", "reject", "pending", "move", "visit", "world");
    /** Subcommands a reviewer may use without having the builder role. */
    private static final List<String> REVIEW_SUBCOMMANDS =
            List.of("approve", "accept", "reject", "pending", "info", "move", "stadiumpos1", "stadiumpos2", "stadiumposfawe", "visit", "world");
    private static final String USAGE = "/stadium <create|delete|list|info|setcentre|setstands|setgoal|goalheight|block|confirm|edit|invite|uninvite|claim|builder|bounds|setpos1|setpos2|setpos3|setpos4|setpos5|stadiumpos1|stadiumpos2|stadiumposfawe|submit|approve|accept|reject|pending|move|visit|world>";

    private final JavaPlugin plugin;
    private final DiscordAnnouncer discord;
    private final StadiumWorld stadiumWorld;
    private final File file;
    private final Map<String, Stadium> stadiums = new LinkedHashMap<>();

    /** The Builder's Guide answers /stadium for players who are in it (nothing they do there is saved). */
    private BuildersGuide guide;

    /** The stadium each builder last worked on, so /stadium confirm and /stadium edit work without a name. */
    private final Map<UUID, String> lastEdited = new HashMap<>();

    private static final int MAX_BUILDER_LENGTH = 64;
    private static final int MAX_NOTE_LENGTH = 200;
    private static final List<String> BOUNDS_ACTIONS = List.of("addpoint", "removepoint", "setpoint");

    private static final double PARTICLE_VIEW_DISTANCE = 40.0;
    private static final double PARTICLE_SPACING = 0.5;
    private static final int MAX_POINTS_PER_EDGE = 300;

    StadiumManager(JavaPlugin plugin, StadiumWorld stadiumWorld) {
        this.plugin = plugin;
        this.stadiumWorld = stadiumWorld;
        this.discord = new DiscordAnnouncer(plugin);
        this.file = new File(plugin.getDataFolder(), "stadiums.yml");
        load();
        stadiumWorld.register("Football", stadiums::values, this::save);
        // Outline the goals of unconfirmed stadiums for builders; confirmed stadiums show nothing.
        plugin.getServer().getScheduler().runTaskTimer(plugin, this::showGoalParticles, 20L, 10L);
    }

    void setGuide(BuildersGuide guide) {
        this.guide = guide;
    }

    StadiumWorld stadiumWorld() {
        return stadiumWorld;
    }

    Stadium get(String name) {
        return stadiums.get(name.toLowerCase());
    }

    /** Draws a practice stadium (never saved) with the same particles a builder sees on their own stadium. */
    void drawPreview(Player viewer, Stadium stadium) {
        if (stadium.confirmed) return;
        for (Team team : Team.values()) drawGoal(viewer, stadium, team);
        drawCenter(viewer, stadium);
        drawBounds(viewer, stadium);
        drawPositions(viewer, stadium);
    }

    List<String> names() {
        return stadiums.values().stream().map(s -> s.name).toList();
    }

    /** Finished, approved stadiums: the only ones games, quickmatches, duels and training may use. */
    List<Stadium> usable() {
        return stadiums.values().stream().filter(Stadium::isUsable).toList();
    }

    List<String> usableNames() {
        return usable().stream().map(s -> s.name).toList();
    }

    // ------------------------------------------------------------------ commands

    /** The "builder" LuckPerms role grants the group.builder permission node. Operators are allowed too. */
    private boolean canBuild(Player player) {
        return player.hasPermission("group.builder") || player.hasPermission("wfsbbfl.stadium");
    }

    @Override
    public boolean onCommand(CommandSender sender, Command command, String label, String[] args) {
        if (!(sender instanceof Player player)) {
            sender.sendMessage(Component.text("Only players can use this command.", NamedTextColor.RED));
            return true;
        }
        // Players in the Builder's Guide get the practice version of every subcommand except /stadium list.
        if (guide != null && guide.handleStadium(player, args)) return true;
        // /stadium list and /stadium visit are open to everyone; every other subcommand needs the builder role.
        boolean listOnly = args.length > 0 && (args[0].equalsIgnoreCase("list") || args[0].equalsIgnoreCase("visit"));
        boolean reviewing = args.length > 0 && isReviewer(player) && REVIEW_SUBCOMMANDS.contains(args[0].toLowerCase());
        if (!listOnly && !reviewing && !canBuild(player)) {
            error(player, "You need the builder role to use /stadium (except /stadium list and /stadium visit).");
            return true;
        }
        if (args.length == 0) {
            error(player, "Usage: " + USAGE);
            return true;
        }

        switch (args[0].toLowerCase()) {
            case "create" -> create(player, args);
            case "delete" -> delete(player, args);
            case "list" -> list(player);
            case "info" -> info(player, args);
            case "setcentre" -> setCenter(player, args);
            case "setstands" -> setStands(player, args);
            case "setgoal" -> setGoal(player, args);
            case "goalheight" -> setGoalHeight(player, args);
            case "block" -> setBlock(player, args);
            case "confirm" -> confirm(player, args);
            case "edit" -> edit(player, args);
            case "invite" -> invite(player, args);
            case "uninvite" -> uninvite(player, args);
            case "claim" -> claim(player, args);
            case "builder" -> setBuilder(player, args);
            case "bounds" -> bounds(player, args);
            case "setpos1" -> setPosition(player, args, 0);
            case "setpos2" -> setPosition(player, args, 1);
            case "setpos3" -> setPosition(player, args, 2);
            case "setpos4" -> setPosition(player, args, 3);
            case "setpos5" -> setPosition(player, args, 4);
            case "submit" -> submit(player, args);
            case "approve" -> approve(player, args);
            case "reject" -> reject(player, args);
            case "pending" -> pending(player);
            case "stadiumpos1" -> setStadiumPos(player, args, 1);
            case "stadiumpos2" -> setStadiumPos(player, args, 2);
            case "stadiumposfawe" -> setStadiumPosFawe(player, args);
            case "accept" -> approve(player, args);
            case "move" -> move(player, args);
            case "visit" -> visit(player, args);
            case "world" -> goToWorld(player);
            default -> error(player, "Unknown subcommand. Use " + USAGE);
        }
        return true;
    }

    @Override
    public List<String> onTabComplete(CommandSender sender, Command command, String alias, String[] args) {
        if (!(sender instanceof Player player)) return List.of();
        if (guide != null) {
            List<String> practice = guide.tabComplete(player, args);
            if (practice != null) return practice;
        }
        if (!canBuild(player)) {
            if (isReviewer(player)) {
                if (args.length == 1) {
                    return filter(List.of("list", "pending", "approve", "accept", "reject", "info", "move", "stadiumpos1", "stadiumpos2", "stadiumposfawe", "visit", "world"), args[0]);
                }
                if (args.length == 2 && args[0].equalsIgnoreCase("move")) {
                    List<String> options = new ArrayList<>(names());
                    options.add("all");
                    return filter(options, args[1]);
                }
                if (args.length == 2 && List.of("approve", "accept", "reject", "info", "stadiumpos1", "stadiumpos2", "stadiumposfawe", "visit").contains(args[0].toLowerCase())) {
                    return filter(names(), args[1]);
                }
                return List.of();
            }
            if (args.length == 1) return filter(List.of("list", "visit"), args[0]);
            return args.length == 2 && args[0].equalsIgnoreCase("visit") ? filter(names(), args[1]) : List.of();
        }

        if (args.length == 1) {
            return filter(SUBCOMMANDS, args[0]);
        }
        String sub = args[0].toLowerCase();
        if (sub.matches("setpos[1-5]")) {
            if (args.length == 2) {
                List<String> options = new ArrayList<>(names());
                options.addAll(List.of("red", "blue"));
                return filter(options, args[1]);
            }
            if (args.length == 3 && get(args[1]) != null) return filter(List.of("red", "blue"), args[2]);
            return List.of();
        }
        if (sub.equals("bounds")) {
            if (args.length == 2) {
                List<String> options = new ArrayList<>(names());
                options.addAll(BOUNDS_ACTIONS);
                return filter(options, args[1]);
            }
            Stadium named = get(args[1]);
            if (args.length == 3 && named != null) return filter(BOUNDS_ACTIONS, args[2]);
            // point numbers for removepoint / setpoint
            Stadium target = named;
            String action = named != null ? args[2].toLowerCase() : args[1].toLowerCase();
            boolean numberSlot = named != null ? args.length == 4 : args.length == 3;
            if (target == null) {
                String last = lastEdited.get(player.getUniqueId());
                target = last == null ? null : stadiums.get(last);
            }
            if (numberSlot && target != null && (action.equals("removepoint") || action.equals("setpoint"))) {
                List<String> numbers = new ArrayList<>();
                for (int i = 1; i <= target.bounds.size(); i++) numbers.add(String.valueOf(i));
                return filter(numbers, args[args.length - 1]);
            }
            return List.of();
        }
        if (args.length == 2 && sub.equals("claim")) {
            return filter(stadiums.values().stream().filter(s -> s.owner == null).map(s -> s.name).toList(), args[1]);
        }
        if (args.length == 2 && sub.equals("move")) {
            List<String> options = new ArrayList<>(names());
            options.add("all");
            return filter(options, args[1]);
        }
        if (args.length == 2 && List.of("delete", "info", "setcentre", "setstands", "confirm", "edit", "submit", "approve", "accept", "reject",
                "stadiumpos1", "stadiumpos2", "stadiumposfawe", "visit").contains(sub)) {
            return filter(names(), args[1]);
        }

        // These commands can leave the stadium name out, which means the stadium you are editing.
        if (List.of("setgoal", "goalheight", "block", "builder", "invite", "uninvite").contains(sub)) {
            Stadium named = get(args[1]);
            int slot = named != null ? args.length - 3 : args.length - 2; // which of the command's own arguments
            Stadium target = named != null ? named : editing(player);
            List<String> options = new ArrayList<>();
            if (args.length == 2) options.addAll(names());
            if (slot < 0) slot = 0; // still typing args[1]: it may be the name or the first real argument
            switch (sub) {
                case "setgoal" -> {
                    if (slot == 0) options.addAll(List.of("red", "blue"));
                    if (slot == 1) options.addAll(List.of("pos1", "pos2", "pos3", "pos4"));
                }
                case "goalheight" -> {
                    if (slot == 0) options.addAll(List.of("red", "blue"));
                    if (slot == 1) options.addAll(List.of("2.5", "3", "3.5", "4", "5"));
                }
                case "block", "builder" -> {
                    if (slot == 0) options.add("reset");
                }
                case "invite" -> {
                    if (slot == 0) options.addAll(Bukkit.getOnlinePlayers().stream().map(Player::getName).toList());
                }
                case "uninvite" -> {
                    if (slot == 0 && target != null) options.addAll(target.editors.values());
                }
                default -> { }
            }
            return filter(options, args[args.length - 1]);
        }
        return List.of();
    }

    private void create(Player player, String[] args) {
        if (args.length < 2) {
            error(player, "Usage: /stadium create <name>");
            return;
        }
        String name = args[1];
        if (!VALID_NAME.matcher(name).matches()) {
            error(player, "Names can only use letters, numbers, - and _ (max 32 characters).");
            return;
        }
        if (name.equalsIgnoreCase("all")) {
            error(player, "\"all\" is reserved (/stadium move all). Pick another name.");
            return;
        }
        if (get(name) != null) {
            error(player, "A stadium called " + name + " already exists.");
            return;
        }
        Stadium created = new Stadium(name);
        created.owner = player.getUniqueId();
        stadiums.put(name.toLowerCase(), created);
        startEditing(player, created);
        save();
        player.sendMessage(Component.text("Created stadium " + name + ". Next: ", NamedTextColor.GREEN)
                .append(Component.text("/stadium setcentre  and  /stadium setgoal <red|blue> <pos1|pos2|pos3|pos4>", NamedTextColor.YELLOW))
                .append(Component.text(", plus /stadium bounds and /stadium setpos1 to setpos5 <red|blue>. You also have to mark the area to copy "
                        + "to the Stadium World with /stadium stadiumpos1 and /stadium stadiumpos2 (two opposite corners of a box around "
                        + "everything). Finish with /stadium confirm.", NamedTextColor.GREEN)));
    }

    private void delete(Player player, String[] args) {
        Stadium stadium = requireStadium(player, args, "delete");
        if (stadium == null || !requireOwner(player, stadium)) return;
        if (stadium.region.busy) {
            error(player, stadium.name + " is being copied to the Stadium World right now. Try again in a moment.");
            return;
        }
        stadiums.remove(stadium.name.toLowerCase());
        stadiumWorld.release(stadium); // its place in the Stadium World is wiped and can be used again
        save();
        player.sendMessage(Component.text("Deleted stadium " + stadium.name + ".", NamedTextColor.YELLOW));
    }

    private void list(Player player) {
        List<Stadium> visible = stadiums.values().stream().filter(s -> canSee(player, s)).toList();
        if (visible.isEmpty()) {
            player.sendMessage(Component.text("There are no stadiums yet. Use /stadium create <name>.", NamedTextColor.YELLOW));
            return;
        }
        player.sendMessage(Component.text("Stadiums:", NamedTextColor.GOLD));
        for (Stadium stadium : visible) {
            Component line = Component.text(stadium.name + " - " + builderName(stadium), NamedTextColor.WHITE);
            if (!stadium.isApproved()) {
                line = line.append(Component.text(" [" + stadium.approval.label + "]",
                        stadium.approval == Stadium.Approval.REJECTED ? NamedTextColor.RED : NamedTextColor.YELLOW));
            }
            String warp = teleportCommand(stadium); // each stadium has an Essentials warp with the same name
            if (BedrockSupport.isBedrock(player)) {
                // Bedrock players can't click chat, so show the command to type instead.
                line = line.append(Component.text(" (" + warp + ")", NamedTextColor.YELLOW));
            } else {
                line = line.append(Component.text(" "))
                        .append(Component.text("[Teleport]", NamedTextColor.GREEN, TextDecoration.BOLD)
                                .clickEvent(ClickEvent.runCommand(warp))
                                .hoverEvent(HoverEvent.showText(
                                        Component.text("Click to teleport to " + stadium.name, NamedTextColor.GRAY))));
            }
            player.sendMessage(line);
        }
    }

    /** The credited builder: the /stadium builder text if one was set, otherwise the owner. */
    private String builderName(Stadium stadium) {
        if (stadium.builder != null) return stadium.builder;
        return stadium.owner == null ? "Unclaimed" : ownerName(stadium);
    }

    /** /stadium builder [name] [builder name...|reset]: optional credit shown in /stadium list. */
    private void setBuilder(Player player, String[] args) {
        // The stadium name is optional: if args[1] is a stadium it is the name, otherwise the text is for the
        // stadium being edited (so a builder credit that happens to match a stadium name needs the name too).
        Stadium stadium;
        int next;
        if (args.length >= 2 && get(args[1]) != null) {
            stadium = get(args[1]);
            next = 2;
        } else {
            stadium = editing(player);
            next = 1;
            if (stadium == null) {
                error(player, "You aren't editing a stadium. Use /stadium edit <name> first, or: /stadium builder <stadium> <builder name|reset>");
                return;
            }
        }
        if (!requireEditable(player, stadium)) return;

        if (args.length <= next) {
            player.sendMessage(statusLine("Builder of " + stadium.name, builderName(stadium)
                    + (stadium.builder == null ? " (owner, default)" : "")));
            return;
        }
        String text = String.join(" ", Arrays.copyOfRange(args, next, args.length)).trim();
        if (text.equalsIgnoreCase("reset") || text.equalsIgnoreCase("none")) {
            stadium.builder = null;
            save();
            player.sendMessage(Component.text("Builder credit of " + stadium.name + " reset to the owner ("
                    + builderName(stadium) + ").", NamedTextColor.GREEN));
            return;
        }
        if (text.length() > MAX_BUILDER_LENGTH) {
            error(player, "Builder credits can be at most " + MAX_BUILDER_LENGTH + " characters.");
            return;
        }
        stadium.builder = text;
        save();
        player.sendMessage(Component.text("Builder of " + stadium.name + " set to " + text + ".", NamedTextColor.GREEN));
    }

    private void info(Player player, String[] args) {
        Target target = target(player, args, "info", 0);
        if (target == null) return;
        Stadium stadium = target.stadium();

        player.sendMessage(Component.text("Stadium " + stadium.name, NamedTextColor.GOLD));
        player.sendMessage(statusLine("Owner", stadium.owner == null ? "unclaimed (use /stadium claim " + stadium.name + ")" : ownerName(stadium)));
        player.sendMessage(statusLine("Builder", builderName(stadium)));
        if (!stadium.editors.isEmpty()) {
            player.sendMessage(statusLine("Invited editors", String.join(", ", stadium.editors.values())));
        }
        player.sendMessage(statusLine("Status", stadium.confirmed ? "confirmed (locked)" : "editing (particles shown)"));
        player.sendMessage(statusLine("Review", stadium.approval.label
                + (stadium.reviewerName != null && stadium.isApproved() ? " by " + stadium.reviewerName : "")));
        if (stadium.approval == Stadium.Approval.REJECTED && stadium.reviewNote != null) {
            player.sendMessage(statusLine("Reviewer's note", stadium.reviewNote));
        }
        player.sendMessage(statusLine("Menu block", stadium.block == null ? "player head (default)" : stadium.block.name()));
        for (Component line : stadiumWorld.infoLines(stadium)) player.sendMessage(line);
        int points = stadium.bounds.size();
        player.sendMessage(statusLine("Bounds", points == 0 ? null
                : points + " point" + (points == 1 ? "" : "s") + (points < 3 ? " (needs at least 3 to make a shape)" : "")));
        List<String> notReady = stadium.missingParts();
        player.sendMessage(statusLine("Ready for matches", notReady.isEmpty() && stadium.isApproved() ? "yes"
                : notReady.isEmpty() ? "no - not approved yet (/testmatch create works for you)" : null));
        for (Team team : Team.values()) {
            int set = stadium.positionsSet(team);
            player.sendMessage(statusLine(team.label + " player positions",
                    set == 0 ? null : set + "/" + Stadium.POSITIONS_PER_TEAM + (set < Stadium.POSITIONS_PER_TEAM ? " (needs all " + Stadium.POSITIONS_PER_TEAM + ")" : " set")));
        }
        player.sendMessage(statusLine("Centre point", stadium.hasCenter() ? describe(stadium.center) : null));
        player.sendMessage(statusLine("Stands point", stadium.hasStands() ? describe(stadium.stands) : null));
        for (Team team : Team.values()) {
            String value = null;
            if (stadium.goalComplete(team)) {
                value = "4 corners set, " + Stadium.formatHeight(stadium.goalHeight(team)) + " blocks high";
            } else if (stadium.cornersSet(team) > 0) {
                value = "incomplete (" + stadium.cornersSet(team) + "/4 corners, all in the same world)";
            }
            player.sendMessage(statusLine(team.label + " goal (defended by " + team.label + ")", value));
        }
    }

    private void setCenter(Player player, String[] args) {
        Target target = target(player, args, "setcentre", 0);
        if (target == null) return;
        Stadium stadium = target.stadium();
        if (!requireEditable(player, stadium)) return;

        stadium.center = player.getLocation().clone();
        save();
        player.sendMessage(Component.text("Centre point of " + stadium.name + " set to "
                + describe(stadium.center) + ". The ball is placed here during freezes.", NamedTextColor.GREEN));
    }

    /** /stadium setstands [name]: where spectators who /match watch from the stands are put. */
    private void setStands(Player player, String[] args) {
        Target target = target(player, args, "setstands", 0);
        if (target == null) return;
        Stadium stadium = target.stadium();
        if (!requireEditable(player, stadium)) return;

        stadium.stands = player.getLocation().clone();
        save();
        player.sendMessage(Component.text("Stands point of " + stadium.name + " set to " + describe(stadium.stands)
                + ". Spectators who watch from the stands are placed here.", NamedTextColor.GREEN));
    }

    /** /stadium block [name] uses the block in your main hand as the stadium's icon in the chest menu. */
    private void setBlock(Player player, String[] args) {
        Stadium stadium;
        int next;
        if (args.length >= 2 && get(args[1]) != null) {
            stadium = get(args[1]);
            next = 2;
        } else if (args.length >= 2 && !args[1].equalsIgnoreCase("reset")) {
            error(player, "No stadium called " + args[1] + ".  Usage: /stadium block [name] [reset]  (hold the block you want in your main hand)");
            return;
        } else {
            stadium = editing(player);
            next = 1;
            if (stadium == null) {
                error(player, "You aren't editing a stadium. Use /stadium edit <name> first, or put the stadium name after /stadium block.");
                return;
            }
        }
        if (!requireEditable(player, stadium)) return;

        if (args.length > next && args[next].equalsIgnoreCase("reset")) {
            stadium.block = null;
            save();
            player.sendMessage(Component.text("Menu block of " + stadium.name + " reset to the player head.",
                    NamedTextColor.GREEN));
            return;
        }

        Material held = player.getInventory().getItemInMainHand().getType();
        if (held.isAir() || !held.isBlock() || !held.isItem()) {
            error(player, "Hold the block you want to use in your main hand first.");
            return;
        }
        stadium.block = held;
        save();
        player.sendMessage(Component.text("Menu block of " + stadium.name + " set to " + held.name() + ".",
                NamedTextColor.GREEN));
    }

    private void setGoal(Player player, String[] args) {
        if (args.length < 3) {
            error(player, "Usage: /stadium setgoal [name] <red|blue> <pos1|pos2|pos3|pos4>");
            return;
        }
        Target target = target(player, args, "setgoal", 2);
        if (target == null) return;
        Stadium stadium = target.stadium();
        int n = target.next();
        if (!requireEditable(player, stadium)) return;
        Team team = parseTeam(args[n]);
        if (team == null) {
            error(player, "The goal must be red or blue.");
            return;
        }
        int index = -1;
        for (int i = 0; i < Stadium.GOAL_CORNERS; i++) {
            if (args[n + 1].equalsIgnoreCase("pos" + (i + 1))) index = i;
        }
        if (index < 0) {
            error(player, "The corner must be pos1, pos2, pos3 or pos4.");
            return;
        }

        // The block you're standing in. Go around the edge of the goal in order: pos1 -> pos2 -> pos3 -> pos4.
        stadium.goals.get(team)[index] = player.getLocation().getBlock().getLocation();
        save();

        Component message = Component.text("Set corner " + (index + 1) + " of the " + team.label + " goal in "
                + stadium.name + " (" + stadium.cornersSet(team) + "/4).", NamedTextColor.GREEN);
        if (stadium.goalComplete(team)) {
            message = message.append(Component.text(" Goal area complete, " + Stadium.formatHeight(stadium.goalHeight(team))
                    + " blocks high. Goals here score for the other team.", NamedTextColor.GREEN));
        }
        player.sendMessage(message);
    }

    private void setGoalHeight(Player player, String[] args) {
        if (args.length < 3) {
            error(player, "Usage: /stadium goalheight [name] <red|blue> <blocks>  (half blocks allowed, e.g. 2.5)");
            return;
        }
        Target target = target(player, args, "goalheight", 2);
        if (target == null) return;
        Stadium stadium = target.stadium();
        int n = target.next();
        if (!requireEditable(player, stadium)) return;
        Team team = parseTeam(args[n]);
        if (team == null) {
            error(player, "The goal must be red or blue.");
            return;
        }
        double height;
        try {
            height = Double.parseDouble(args[n + 1]);
        } catch (NumberFormatException e) {
            error(player, "The height must be a number, like 3 or 2.5.");
            return;
        }
        if (Double.isNaN(height) || height < 0.5 || height > 64) {
            error(player, "The height must be between 0.5 and 64 blocks.");
            return;
        }
        height = Math.round(height * 2) / 2.0; // snap to whole or half blocks (slabs)

        stadium.goalHeights.put(team, height);
        save();
        player.sendMessage(Component.text("The " + team.label + " goal in " + stadium.name + " is now " + Stadium.formatHeight(height)
                + " blocks high, measured up from its lowest corner block.", NamedTextColor.GREEN));
    }

    /** Refuses (and explains) if the stadium is confirmed; otherwise remembers it as the one being worked on. */
    private boolean requireEditable(Player player, Stadium stadium) {
        if (!requireAccess(player, stadium)) return false;
        if (stadium.region.busy) {
            error(player, stadium.name + " is being copied to the Stadium World right now. Try again in a moment.");
            return false;
        }
        if (stadium.confirmed || stadium.region.active) {
            error(player, stadium.name + " is confirmed and locked. Use /stadium edit " + stadium.name + " to change it.");
            return false;
        }
        startEditing(player, stadium);
        resetApproval(stadium); // safety net: changing an approved stadium always sends it back for review
        return true;
    }

    /** Any change takes a stadium out of the approved list until a reviewer has looked at it again. */
    private void resetApproval(Stadium stadium) {
        if (stadium.approval == Stadium.Approval.DRAFT) return;
        stadium.approval = Stadium.Approval.DRAFT;
        stadium.reviewedBy = null;
        stadium.reviewerName = null;
        stadium.reviewNote = null;
        stadium.resultUnseen = false;
        save();
    }

    /** /stadium bounds [stadium] <addpoint|removepoint|setpoint> [number] edits the stadium bounds polygon. */
    private void bounds(Player player, String[] args) {
        String usage = "Usage: /stadium bounds [stadium] <addpoint | removepoint [number] | setpoint <number>>";

        Stadium stadium = null;
        int next = 1;
        if (args.length >= 2 && get(args[1]) != null) {
            stadium = get(args[1]);
            next = 2;
        } else if (args.length >= 2 && !BOUNDS_ACTIONS.contains(args[1].toLowerCase())) {
            error(player, "No stadium called " + args[1] + ".");
            return;
        } else {
            String last = lastEdited.get(player.getUniqueId());
            if (last != null) stadium = stadiums.get(last);
        }
        if (stadium == null || args.length <= next) {
            error(player, stadium == null ? "Name a stadium first: /stadium bounds <stadium> <addpoint|removepoint|setpoint>" : usage);
            return;
        }
        if (!requireEditable(player, stadium)) return;

        String action = args[next].toLowerCase();
        List<Location> points = stadium.bounds;
        Location here = player.getLocation().getBlock().getLocation();

        switch (action) {
            case "addpoint" -> {
                if (points.size() >= Stadium.MAX_BOUNDS_POINTS) {
                    error(player, "A stadium can have at most " + Stadium.MAX_BOUNDS_POINTS + " bounds points.");
                    return;
                }
                if (!points.isEmpty() && !sameWorld(points.get(0), here)) {
                    error(player, "Bounds points must all be in the same world.");
                    return;
                }
                points.add(here);
                save();
                player.sendMessage(Component.text("Added bounds point " + points.size() + " to " + stadium.name + " at "
                        + describeBlock(here) + boundsHint(points.size()), NamedTextColor.GREEN));
            }
            case "removepoint" -> {
                if (points.isEmpty()) {
                    error(player, stadium.name + " has no bounds points to remove.");
                    return;
                }
                int index = points.size() - 1; // the last point unless a number is given
                if (args.length > next + 1) {
                    index = parsePoint(player, args[next + 1], points.size());
                    if (index < 0) return;
                }
                points.remove(index);
                save();
                player.sendMessage(Component.text("Removed bounds point " + (index + 1) + " from " + stadium.name
                        + ". " + points.size() + " left" + (points.isEmpty() ? "" : " (the points after it moved down one number)")
                        + ".", NamedTextColor.YELLOW));
            }
            case "setpoint" -> {
                if (args.length <= next + 1) {
                    error(player, "Usage: /stadium bounds [stadium] setpoint <number>  (stand where the point should go)");
                    return;
                }
                int index = parsePoint(player, args[next + 1], points.size());
                if (index < 0) return;
                if (points.size() > 1 && !sameWorld(points.get(index == 0 ? 1 : 0), here)) {
                    error(player, "Bounds points must all be in the same world.");
                    return;
                }
                points.set(index, here);
                save();
                player.sendMessage(Component.text("Moved bounds point " + (index + 1) + " of " + stadium.name + " to "
                        + describeBlock(here) + ".", NamedTextColor.GREEN));
            }
            default -> error(player, usage);
        }
    }

    /** /stadium setpos1 to setpos5 [stadium] <red|blue>: where one of the team's players stands during freezes. */
    private void setPosition(Player player, String[] args, int index) {
        String sub = "setpos" + (index + 1);
        String usage = "Usage: /stadium " + sub + " [stadium] <red|blue>  (stand where the player should be placed)";

        Stadium stadium = null;
        int next = 1;
        if (args.length >= 2 && get(args[1]) != null) {
            stadium = get(args[1]);
            next = 2;
        } else if (args.length >= 2 && parseTeam(args[1]) == null) {
            error(player, "No stadium called " + args[1] + ".");
            return;
        } else {
            String last = lastEdited.get(player.getUniqueId());
            if (last != null) stadium = stadiums.get(last);
        }
        if (stadium == null || args.length <= next) {
            error(player, stadium == null ? "Name a stadium first: /stadium " + sub + " <stadium> <red|blue>" : usage);
            return;
        }
        Team team = parseTeam(args[next]);
        if (team == null) {
            error(player, usage);
            return;
        }
        if (!requireEditable(player, stadium)) return;

        stadium.positions.get(team)[index] = player.getLocation().clone();
        save();
        player.sendMessage(Component.text("Set player position " + (index + 1) + " for the " + team.label + " team in "
                + stadium.name + " (" + stadium.positionsSet(team) + "/" + Stadium.POSITIONS_PER_TEAM + ").", NamedTextColor.GREEN));
    }

    /** Converts "3" into index 2, or explains the problem and returns -1. */
    private int parsePoint(Player player, String text, int size) {
        int number;
        try {
            number = Integer.parseInt(text);
        } catch (NumberFormatException e) {
            error(player, "The point must be a number, like 1.");
            return -1;
        }
        if (number < 1 || number > size) {
            error(player, size == 0 ? "There are no bounds points yet." : "The point must be between 1 and " + size + ".");
            return -1;
        }
        return number - 1;
    }

    private boolean sameWorld(Location a, Location b) {
        return a.getWorld() != null && a.getWorld().equals(b.getWorld());
    }

    private String describeBlock(Location l) {
        return l.getBlockX() + ", " + l.getBlockY() + ", " + l.getBlockZ();
    }

    private String boundsHint(int points) {
        return points < 3 ? " (add at least " + (3 - points) + " more to make a shape)." : ".";
    }

    private boolean isAdmin(Player player) {
        return player.hasPermission("wfsbbfl.stadium.admin");
    }

    private boolean canEditStadium(Player player, Stadium stadium) {
        return isAdmin(player) || player.getUniqueId().equals(stadium.owner) || stadium.editors.containsKey(player.getUniqueId());
    }

    private String ownerName(Stadium stadium) {
        if (stadium.owner == null) return "nobody";
        String name = Bukkit.getOfflinePlayer(stadium.owner).getName();
        return name != null ? name : stadium.owner.toString();
    }

    /** The owner, an invited editor or an admin may change a stadium. Unclaimed ones must be claimed first. */
    private boolean requireAccess(Player player, Stadium stadium) {
        if (stadium.owner == null && !isAdmin(player)) {
            error(player, stadium.name + " has no owner yet. Use /stadium claim " + stadium.name + " to take it.");
            return false;
        }
        if (!canEditStadium(player, stadium)) {
            error(player, stadium.name + " belongs to " + ownerName(stadium) + ". Ask them to /stadium invite you.");
            return false;
        }
        return true;
    }

    /** Only the owner (or an admin) may delete a stadium or manage who can edit it. */
    private boolean requireOwner(Player player, Stadium stadium) {
        if (stadium.owner == null && !isAdmin(player)) {
            error(player, stadium.name + " has no owner yet. Use /stadium claim " + stadium.name + " to take it.");
            return false;
        }
        if (!isAdmin(player) && !player.getUniqueId().equals(stadium.owner)) {
            error(player, "Only the owner of " + stadium.name + " (" + ownerName(stadium) + ") can do that.");
            return false;
        }
        return true;
    }

    /** /stadium invite [stadium] <player>: lets another builder edit the stadium too. */
    private void invite(Player player, String[] args) {
        if (args.length < 2) {
            error(player, "Usage: /stadium invite [stadium] <player>");
            return;
        }
        Target tgt = target(player, args, "invite", 1);
        if (tgt == null) return;
        Stadium stadium = tgt.stadium();
        String who = args[tgt.next()];
        if (!requireOwner(player, stadium)) return;

        Player target = Bukkit.getPlayerExact(who);
        if (target == null) {
            error(player, who + " needs to be online to be invited.");
            return;
        }
        if (target.getUniqueId().equals(stadium.owner)) {
            error(player, target.getName() + " already owns " + stadium.name + ".");
            return;
        }
        if (!canBuild(target)) {
            error(player, target.getName() + " needs the builder role before they can use /stadium.");
            return;
        }
        if (stadium.editors.containsKey(target.getUniqueId())) {
            error(player, target.getName() + " is already invited to " + stadium.name + ".");
            return;
        }

        stadium.editors.put(target.getUniqueId(), target.getName());
        save();
        player.sendMessage(Component.text("Invited " + target.getName() + " to edit " + stadium.name + ".", NamedTextColor.GREEN));
        target.sendMessage(Component.text(player.getName() + " invited you to edit the stadium " + stadium.name
                + ". Use /stadium edit " + stadium.name + " to start.", NamedTextColor.GREEN));
    }

    /** /stadium uninvite [stadium] <player>: takes someone's editing access away again. */
    private void uninvite(Player player, String[] args) {
        if (args.length < 2) {
            error(player, "Usage: /stadium uninvite [stadium] <player>");
            return;
        }
        Target tgt = target(player, args, "uninvite", 1);
        if (tgt == null) return;
        Stadium stadium = tgt.stadium();
        String who = args[tgt.next()];
        if (!requireOwner(player, stadium)) return;

        UUID found = null;
        for (Map.Entry<UUID, String> entry : stadium.editors.entrySet()) {
            if (entry.getValue().equalsIgnoreCase(who)) found = entry.getKey();
        }
        if (found == null) {
            error(player, who + " isn't invited to " + stadium.name + ".");
            return;
        }
        String name = stadium.editors.remove(found);
        save();
        player.sendMessage(Component.text(name + " can no longer edit " + stadium.name + ".", NamedTextColor.YELLOW));
    }

    /** /stadium claim <stadium>: takes ownership of a stadium that was made before owners existed. */
    private void claim(Player player, String[] args) {
        Stadium stadium = requireStadium(player, args, "claim");
        if (stadium == null) return;
        if (stadium.owner != null) {
            error(player, stadium.name + " is already owned by " + ownerName(stadium) + ".");
            return;
        }
        stadium.owner = player.getUniqueId();
        save();
        player.sendMessage(Component.text("You now own " + stadium.name + ". Use /stadium edit " + stadium.name
                + " to change it, and /stadium invite to let others help.", NamedTextColor.GREEN));
        List<String> missing = stadium.missingParts();
        if (!missing.isEmpty()) {
            player.sendMessage(Component.text("It still needs: " + String.join(", ", missing)
                    + " before it can be used in matches.", NamedTextColor.YELLOW));
        }
    }

    // ------------------------------------------------------------------ the Stadium World

    /** /stadium stadiumpos1|stadiumpos2 [name]: one corner of the box that is copied to the Stadium World. */
    private void setStadiumPos(Player player, String[] args, int which) {
        Stadium stadium = namedOrLast(player, args, "stadiumpos" + which);
        if (stadium == null) return;
        // Reviewers may set it too, so stadiums from before this existed can be moved without their owner.
        if (!isReviewer(player) && !requireAccess(player, stadium)) return;
        stadiumWorld.setPos(player, stadium, which, this::save);
    }

    /** /stadium stadiumposfawe [name]: both corners of the box from the player's FAWE selection. */
    private void setStadiumPosFawe(Player player, String[] args) {
        Stadium stadium = namedOrLast(player, args, "stadiumposfawe");
        if (stadium == null) return;
        if (!isReviewer(player) && !requireAccess(player, stadium)) return; // same rule as stadiumpos1 and 2
        stadiumWorld.setPosFromSelection(player, stadium, this::save);
    }

    /** /stadium move <name|all>: no longer needed; copies are generated for each game. */
    private void move(Player player, String[] args) {
        if (args.length >= 2 && args[1].equalsIgnoreCase("all")) {
            stadiumWorld.handleMoveAll(player, stadiums.values(), this::save);
            return;
        }
        Stadium stadium = requireStadium(player, args, "move");
        if (stadium == null) return;
        stadiumWorld.handleMove(player, stadium, this::save);
    }

    /** /stadium visit <name>: goes to the stands (or centre) of a stadium, wherever it is. */
    private void visit(Player player, String[] args) {
        Stadium stadium = requireStadium(player, args, "visit");
        if (stadium == null) return;
        if (!canSee(player, stadium)) {
            error(player, "No stadium called " + args[1] + ".");
            return;
        }
        Location to = stadium.hasStands() ? stadium.stands : stadium.hasCenter() ? stadium.center : null;
        if (to == null) {
            error(player, stadium.name + " has no stands or centre point to go to yet.");
            return;
        }
        player.teleport(BuildWorldSupport.live(to));
        player.sendMessage(Component.text("Teleported to " + stadium.name + ".", NamedTextColor.GREEN));
    }

    /** /stadium world: reviewers and admins go to the Stadium World's spawn platform. */
    private void goToWorld(Player player) {
        if (!isReviewer(player)) {
            error(player, "Only stadium reviewers can do that.");
            return;
        }
        if (stadiumWorld.world() == null) {
            error(player, "The Stadium World doesn't exist (it could not be created, see the server log).");
            return;
        }
        player.teleport(stadiumWorld.hub());
        player.sendMessage(Component.text("Welcome to the Stadium World. Use /stadium visit <name> to go to a stadium.", NamedTextColor.GREEN));
    }

    /** Moved stadiums are reached with /stadium visit (the Essentials warp still points at the original build). */
    private String teleportCommand(Stadium stadium) {
        return stadium.region.active ? "/stadium visit " + stadium.name : "/warp " + stadium.name;
    }

    // ------------------------------------------------------------------ review (approval)

    /** Reviewers (and admins) approve or reject stadiums. Give the wfsbbfl.stadium.review permission to reviewers/admins. */
    boolean isReviewer(Player player) {
        return player.hasPermission("wfsbbfl.stadium.review") || isAdmin(player);
    }

    /** Approved stadiums are public; the rest are only shown to the people who work on or review them. */
    private boolean canSee(Player player, Stadium stadium) {
        return stadium.isApproved() || canEditStadium(player, stadium) || isReviewer(player);
    }

    /**
     * The stadiums this player may run a /testmatch on: finished ones they own or were invited to edit, or any
     * finished stadium for a reviewer (so they can try one out before approving it).
     */
    List<Stadium> testable(Player player) {
        List<Stadium> result = new ArrayList<>();
        for (Stadium stadium : stadiums.values()) {
            if (stadium.isComplete() && canTest(player, stadium)) result.add(stadium);
        }
        return result;
    }

    boolean canTest(Player player, Stadium stadium) {
        return player.getUniqueId().equals(stadium.owner) || stadium.editors.containsKey(player.getUniqueId())
                || isReviewer(player);
    }

    /** /stadium submit [name]: asks the reviewers to look at a finished, confirmed stadium. */
    private void submit(Player player, String[] args) {
        Stadium stadium = namedOrLast(player, args, "submit");
        if (stadium == null || !requireAccess(player, stadium)) return;
        switch (stadium.approval) {
            case APPROVED -> {
                error(player, stadium.name + " is already approved.");
                return;
            }
            case PENDING -> {
                error(player, stadium.name + " is already waiting for a reviewer.");
                return;
            }
            default -> { }
        }
        if (!stadium.confirmed) {
            error(player, "Use /stadium confirm " + stadium.name + " first: stadiums are submitted once they are locked.");
            return;
        }
        List<String> missing = missingParts(stadium);
        if (!missing.isEmpty()) {
            error(player, stadium.name + " isn't finished yet. Still missing: " + String.join(", ", missing) + ".");
            return;
        }

        stadium.approval = Stadium.Approval.PENDING;
        stadium.reviewNote = null;
        stadium.resultUnseen = false;
        save();
        player.sendMessage(Component.text("Submitted " + stadium.name + " for review. You will be told when a reviewer has decided. "
                + "Until then you can still try it with /testmatch create.", NamedTextColor.GREEN));
        discord.stadiumReview("submitted-message", Map.of("type", "Football", "player", player.getName(), "stadium", stadium.name,
                "builder", builderName(stadium)));
        for (Player online : Bukkit.getOnlinePlayers()) {
            if (!isReviewer(online) || online.equals(player)) continue;
            online.sendMessage(Component.text(player.getName() + " submitted the stadium " + stadium.name
                    + " for review. Use /stadium pending to see the queue.", NamedTextColor.GOLD));
        }
    }

    /** /stadium pending: the stadiums waiting for a reviewer (reviewers only). */
    /** Another kind of stadium (Smash, One-Bounce...) whose waiting stadiums /stadium pending also lists. */
    record PendingSource(String label, String testWord, String command, Supplier<List<String>> names) { }

    private final List<PendingSource> pendingSources = new ArrayList<>();

    void addPendingSource(String label, String testWord, String command, Supplier<List<String>> names) {
        pendingSources.add(new PendingSource(label, testWord, command, names));
    }

    private void pending(Player player) {
        if (!isReviewer(player)) {
            error(player, "Only stadium reviewers can do that.");
            return;
        }
        List<Stadium> queue = stadiums.values().stream().filter(s -> s.approval == Stadium.Approval.PENDING).toList();
        boolean otherTypes = false;
        for (PendingSource source : pendingSources) {
            List<String> names = source.names().get();
            if (names.isEmpty()) continue;
            if (!otherTypes) player.sendMessage(Component.text(queue.isEmpty() ? "Waiting for review:" : "Other kinds of stadium waiting for review:",
                    NamedTextColor.GOLD));
            otherTypes = true;
            for (String name : names) {
                player.sendMessage(Component.text(" " + source.label() + ": " + name + "  (/testmatch " + source.testWord() + " " + name
                        + ", then /" + source.command() + " approve or reject)", NamedTextColor.WHITE));
            }
        }
        if (queue.isEmpty()) {
            if (!otherTypes) player.sendMessage(Component.text("No stadiums are waiting for review.", NamedTextColor.YELLOW));
            return;
        }
        player.sendMessage(Component.text("Football stadiums waiting for review (" + queue.size() + "):", NamedTextColor.GOLD));
        for (Stadium stadium : queue) {
            Component line = Component.text(stadium.name + " - " + builderName(stadium) + " ", NamedTextColor.WHITE);
            String warp = teleportCommand(stadium);
            if (BedrockSupport.isBedrock(player)) {
                line = line.append(Component.text("(" + warp + ")", NamedTextColor.YELLOW));
            } else {
                line = line.append(Component.text("[Teleport]", NamedTextColor.GREEN, TextDecoration.BOLD)
                        .clickEvent(ClickEvent.runCommand(warp))
                        .hoverEvent(HoverEvent.showText(Component.text("Click to teleport to " + stadium.name, NamedTextColor.GRAY))));
            }
            player.sendMessage(line);
        }
        player.sendMessage(Component.text("Try one with /testmatch create, then /stadium approve <name> or /stadium reject <name> <reason>.",
                NamedTextColor.GRAY));
    }

    /** /stadium approve <name>: lets everyone use the stadium in games. */
    private void approve(Player reviewer, String[] args) {
        if (!isReviewer(reviewer)) {
            error(reviewer, "Only stadium reviewers can approve stadiums.");
            return;
        }
        Stadium stadium = requireStadium(reviewer, args, "approve");
        if (stadium == null) return;
        if (!isAdmin(reviewer) && reviewer.getUniqueId().equals(stadium.owner)) {
            error(reviewer, "You can't approve your own stadium. Ask another reviewer.");
            return;
        }
        if (stadium.isApproved()) {
            error(reviewer, stadium.name + " is already approved.");
            return;
        }
        if (!stadium.confirmed) {
            error(reviewer, stadium.name + " is still being edited. Wait until the owner has confirmed it.");
            return;
        }
        List<String> missing = missingParts(stadium);
        if (!missing.isEmpty()) {
            error(reviewer, stadium.name + " isn't finished (still missing: " + String.join(", ", missing) + ").");
            return;
        }

        stadium.approval = Stadium.Approval.APPROVED;
        stadium.reviewedBy = reviewer.getUniqueId();
        stadium.reviewerName = reviewer.getName();
        stadium.reviewNote = null;
        stadium.resultUnseen = true;
        save();
        reviewer.sendMessage(Component.text("Approved " + stadium.name + ". It can now be used in games by everyone.", NamedTextColor.GREEN));
        if (plugin.getConfig().getBoolean("stadium-review.announce-decisions", true)) {
            discord.stadiumReview("approved-message", Map.of("type", "Football", "reviewer", reviewer.getName(), "stadium", stadium.name,
                    "builder", builderName(stadium), "player", ownerName(stadium)));
        }
        Player owner = stadium.owner == null ? null : Bukkit.getPlayer(stadium.owner);
        if (owner != null) {
            stadium.resultUnseen = false;
            save();
            owner.sendMessage(Component.text("Your stadium " + stadium.name + " was approved by " + reviewer.getName()
                    + ". It can now be used in games!", NamedTextColor.GREEN, TextDecoration.BOLD));
        }
        // An accepted stadium always lives in the Stadium World: copy it there now.
        stadiumWorld.afterApproval(reviewer, stadium, this::save);
    }

    /** /stadium reject <name> [reason]: sends it back to the builder (also takes an approved stadium out of games). */
    private void reject(Player reviewer, String[] args) {
        if (!isReviewer(reviewer)) {
            error(reviewer, "Only stadium reviewers can reject stadiums.");
            return;
        }
        Stadium stadium = requireStadium(reviewer, args, "reject");
        if (stadium == null) return;
        String note = args.length > 2 ? String.join(" ", Arrays.copyOfRange(args, 2, args.length)).trim() : "";
        if (note.length() > MAX_NOTE_LENGTH) {
            error(reviewer, "The reason can be at most " + MAX_NOTE_LENGTH + " characters.");
            return;
        }
        if (stadium.approval == Stadium.Approval.REJECTED) {
            error(reviewer, stadium.name + " was already rejected.");
            return;
        }

        stadium.approval = Stadium.Approval.REJECTED;
        stadium.reviewedBy = reviewer.getUniqueId();
        stadium.reviewerName = reviewer.getName();
        stadium.reviewNote = note.isEmpty() ? null : note;
        stadium.resultUnseen = true;
        save();
        reviewer.sendMessage(Component.text("Rejected " + stadium.name + ". It can't be used in games"
                + (note.isEmpty() ? " (tip: add a reason after the name so the builder knows what to fix)." : "."), NamedTextColor.YELLOW));
        if (plugin.getConfig().getBoolean("stadium-review.announce-decisions", true)) {
            discord.stadiumReview("rejected-message", Map.of("type", "Football", "reviewer", reviewer.getName(), "stadium", stadium.name,
                    "builder", builderName(stadium), "player", ownerName(stadium),
                    "reason", note.isEmpty() ? "No reason given." : note));
        }
        Player owner = stadium.owner == null ? null : Bukkit.getPlayer(stadium.owner);
        if (owner != null) {
            stadium.resultUnseen = false;
            save();
            tellRejected(owner, stadium);
        }
    }

    private void tellRejected(Player owner, Stadium stadium) {
        owner.sendMessage(Component.text("Your stadium " + stadium.name + " needs changes before it can be used in games"
                + (stadium.reviewerName == null ? "" : " (reviewed by " + stadium.reviewerName + ")")
                + (stadium.reviewNote == null ? "." : ": " + stadium.reviewNote), NamedTextColor.RED));
        owner.sendMessage(Component.text("Use /stadium edit " + stadium.name + ", fix it, then /stadium confirm and /stadium submit.",
                NamedTextColor.YELLOW));
    }

    /** On join: tell an owner how a review turned out while they were away, or that a finished stadium isn't submitted. */
    private void remindApproval(Player player, Stadium stadium) {
        if (stadium.resultUnseen) {
            stadium.resultUnseen = false;
            save();
            if (stadium.isApproved()) {
                player.sendMessage(Component.text("Your stadium " + stadium.name + " was approved"
                        + (stadium.reviewerName == null ? "" : " by " + stadium.reviewerName) + ". It can now be used in games!",
                        NamedTextColor.GREEN, TextDecoration.BOLD));
            } else if (stadium.approval == Stadium.Approval.REJECTED) {
                tellRejected(player, stadium);
            }
            return;
        }
        if (stadium.approval == Stadium.Approval.REJECTED) {
            tellRejected(player, stadium);
        } else if (stadium.approval == Stadium.Approval.DRAFT && stadium.confirmed) {
            player.sendMessage(Component.text("Your stadium ", NamedTextColor.YELLOW)
                    .append(Component.text(stadium.name, NamedTextColor.GOLD))
                    .append(Component.text(" is finished but not submitted for review, so only you can try it (/testmatch create). "
                            + "Use /stadium submit " + stadium.name + " when it's ready.", NamedTextColor.YELLOW)));
        }
    }

    /**
     * Makes this stadium the one the player is editing. A player edits one stadium at a time, so the one they were
     * editing before is locked (as if confirmed) unless another builder is still working on it.
     */
    private void startEditing(Player player, Stadium target) {
        String targetKey = target.name.toLowerCase();
        String previousKey = lastEdited.put(player.getUniqueId(), targetKey);
        if (previousKey == null || previousKey.equals(targetKey)) return;

        Stadium previous = stadiums.get(previousKey);
        if (previous == null || previous.confirmed) return;
        if (lastEdited.containsValue(previousKey)) return; // someone else is still editing it

        previous.confirmed = true;
        save();
        Component message = Component.text("Stopped editing " + previous.name + " and locked it. Use /stadium edit "
                + previous.name + " to carry on with it.", NamedTextColor.YELLOW);
        List<String> missing = missingParts(previous);
        if (!missing.isEmpty()) {
            message = message.append(Component.text(" It is still missing: " + String.join(", ", missing) + ".",
                    NamedTextColor.RED));
        }
        player.sendMessage(message);
    }

    /** Everything still needed before confirming, submitting or accepting: the stadium itself and its stadium area. */
    private List<String> missingParts(Stadium stadium) {
        List<String> missing = new ArrayList<>(stadium.missingParts());
        missing.addAll(stadiumWorld.problems(stadium));
        return missing;
    }

    /** Owners are reminded on every join until each of their stadiums has everything it needs. */
    @EventHandler
    public void onJoin(PlayerJoinEvent event) {
        Player player = event.getPlayer();
        plugin.getServer().getScheduler().runTaskLater(plugin, () -> remindOwner(player), 60L); // after the join spam
    }

    private void remindOwner(Player player) {
        if (!player.isOnline()) return;
        for (Stadium stadium : stadiums.values()) {
            if (!player.getUniqueId().equals(stadium.owner)) continue;
            if (!stadium.region.hasPositions() && !stadium.region.active) {
                player.sendMessage(Component.text("Your stadium ", NamedTextColor.YELLOW)
                        .append(Component.text(stadium.name, NamedTextColor.GOLD))
                        .append(Component.text(" needs its stadium area so it can be copied to the Stadium World: stand in two opposite corners "
                                + "of a box around everything and use /stadium stadiumpos1 " + stadium.name + " and /stadium stadiumpos2 "
                                + stadium.name + ".", NamedTextColor.YELLOW)));
            }
            List<String> missing = stadium.missingParts();
            if (missing.isEmpty()) {
                remindApproval(player, stadium);
                continue;
            }
            player.sendMessage(Component.text("Your stadium ", NamedTextColor.YELLOW)
                    .append(Component.text(stadium.name, NamedTextColor.GOLD))
                    .append(Component.text(" can't be used in matches yet. Still needed: ", NamedTextColor.YELLOW))
                    .append(Component.text(String.join(", ", missing), NamedTextColor.RED))
                    .append(Component.text(". Use /stadium edit " + stadium.name + " to finish it.", NamedTextColor.YELLOW)));
        }
    }

    /** The stadium named in args[1], or else the one this player last worked on. */
    private Stadium namedOrLast(Player player, String[] args, String sub) {
        Stadium stadium = null;
        if (args.length >= 2) {
            stadium = get(args[1]);
            if (stadium == null) {
                error(player, "No stadium called " + args[1] + ".");
                return null;
            }
        } else {
            String last = lastEdited.get(player.getUniqueId());
            if (last != null) stadium = stadiums.get(last);
            if (stadium == null) {
                error(player, "Usage: /stadium " + sub + " <name>");
                return null;
            }
        }
        return stadium;
    }

    /** /stadium confirm [name]: locks the stadium and hides its goal particles. */
    private void confirm(Player player, String[] args) {
        Stadium stadium = namedOrLast(player, args, "confirm");
        if (stadium == null || !requireAccess(player, stadium)) return;
        if (stadium.confirmed) {
            error(player, stadium.name + " is already confirmed.");
            return;
        }

        List<String> missing = missingParts(stadium);
        if (!missing.isEmpty()) {
            error(player, stadium.name + " isn't finished yet. Still missing: " + String.join(", ", missing) + ".");
            return;
        }

        stadium.confirmed = true;
        save();
        player.sendMessage(Component.text("Confirmed " + stadium.name + ". The particles are gone and it is locked. Use /stadium edit "
                + stadium.name + " to change it again.", NamedTextColor.GREEN));
        player.sendMessage(Component.text("Try it out with /testmatch create. When you're happy with it, use /stadium submit "
                + stadium.name + " so a reviewer can approve it for everyone.", NamedTextColor.YELLOW));
    }

    /** /stadium edit [name]: unlocks the stadium and brings the goal particles back. */
    private void edit(Player player, String[] args) {
        Stadium stadium = namedOrLast(player, args, "edit");
        if (stadium == null || !requireAccess(player, stadium)) return;
        if (!stadium.confirmed && stadium.name.toLowerCase().equals(lastEdited.get(player.getUniqueId()))) {
            error(player, "You are already editing " + stadium.name + ".");
            return;
        }
        boolean wasMoved = stadium.region.active;
        String cannotReturn = stadiumWorld.unmove(stadium, this::save); // points go back to the build world
        if (cannotReturn != null) {
            error(player, cannotReturn);
            return;
        }
        startEditing(player, stadium); // locks whatever this player was editing before
        boolean wasReviewed = stadium.approval != Stadium.Approval.DRAFT;
        stadium.confirmed = false;
        resetApproval(stadium);
        save();
        player.sendMessage(Component.text("Editing " + stadium.name + ". The goal particles are back; use /stadium confirm when you are done.",
                NamedTextColor.GREEN));
        if (wasMoved) {
            player.sendMessage(Component.text("It was in the Stadium World. Its points are back in the world you built it in; edit your original "
                    + "build there. Games use your build as it is when they start.",
                    NamedTextColor.YELLOW));
        }
        if (wasReviewed) {
            player.sendMessage(Component.text(stadium.name + " is no longer approved and can't be used in games by others until you "
                    + "/stadium confirm and /stadium submit it again. You can still try it with /testmatch create.", NamedTextColor.YELLOW));
        }
    }

    // ------------------------------------------------------------------ particles

    /** Each builder only sees the particles of the stadium they are editing themselves. */
    private void showGoalParticles() {
        for (Player viewer : Bukkit.getOnlinePlayers()) {
            String key = lastEdited.get(viewer.getUniqueId());
            if (key == null) continue;
            Stadium stadium = stadiums.get(key);
            if (stadium == null || stadium.confirmed) continue;
            if (!canBuild(viewer) || !canEditStadium(viewer, stadium)) continue;

            for (Team team : Team.values()) drawGoal(viewer, stadium, team);
            drawCenter(viewer, stadium);
            drawBounds(viewer, stadium);
            drawPositions(viewer, stadium);
            drawStands(viewer, stadium);
            drawRegion(viewer, stadium);
        }
    }

    /** Outlines the stadium area (stadiumpos1 to stadiumpos2) in orange; a single corner is marked with a beam. */
    private void drawRegion(Player viewer, Stadium stadium) {
        Region r = stadium.region;
        if (r.posWorld == null || !viewer.getWorld().getName().equals(r.posWorld)) return;
        Particle.DustOptions dust = new Particle.DustOptions(Color.ORANGE, 1.2f);
        if (!r.hasPositions()) {
            int x = r.has1 ? r.x1 : r.x2;
            int y = r.has1 ? r.y1 : r.y2;
            int z = r.has1 ? r.z1 : r.z2;
            drawLine(viewer, dust, x + 0.5, y, z + 0.5, x + 0.5, y + 3, z + 0.5);
            return;
        }
        double x0 = r.minX();
        double y0 = r.minY();
        double z0 = r.minZ();
        double x1 = r.maxX() + 1.0;
        double y1 = r.maxY() + 1.0;
        double z1 = r.maxZ() + 1.0;
        double[][] corners = {
                {x0, y0, z0}, {x1, y0, z0}, {x1, y0, z1}, {x0, y0, z1},
                {x0, y1, z0}, {x1, y1, z0}, {x1, y1, z1}, {x0, y1, z1}};
        int[][] edges = {{0, 1}, {1, 2}, {2, 3}, {3, 0}, {4, 5}, {5, 6}, {6, 7}, {7, 4}, {0, 4}, {1, 5}, {2, 6}, {3, 7}};
        for (int[] edge : edges) {
            double[] a = corners[edge[0]];
            double[] b = corners[edge[1]];
            drawLine(viewer, dust, 1.0, a[0], a[1], a[2], b[0], b[1], b[2]);
        }
    }

    /** Marks the stands point (where stand spectators are placed) with a green ring and a beam above it. */
    private void drawStands(Player viewer, Stadium stadium) {
        if (!stadium.hasStands() || !sameWorld(stadium.stands, viewer.getLocation())) return;
        Location s = stadium.stands;
        if (s.distanceSquared(viewer.getLocation()) > PARTICLE_VIEW_DISTANCE * PARTICLE_VIEW_DISTANCE) return;

        Particle.DustOptions dust = new Particle.DustOptions(Color.LIME, 1.2f);
        int points = 12;
        for (int i = 0; i < points; i++) {
            double angle = 2 * Math.PI * i / points;
            viewer.spawnParticle(Particle.DUST, s.getX() + Math.cos(angle) * 0.7, s.getY() + 0.1,
                    s.getZ() + Math.sin(angle) * 0.7, 1, 0, 0, 0, 0, dust);
        }
        drawLine(viewer, dust, s.getX(), s.getY(), s.getZ(), s.getX(), s.getY() + 3, s.getZ());
    }

    /** Marks each player position with a ring and a short beam in the team's colour. */
    private void drawPositions(Player viewer, Stadium stadium) {
        for (Team team : Team.values()) {
            Particle.DustOptions dust = new Particle.DustOptions(Color.fromRGB(team.color.value()), 1.0f);
            for (Location spot : stadium.positions.get(team)) {
                if (spot == null || !sameWorld(spot, viewer.getLocation())) continue;
                if (spot.distanceSquared(viewer.getLocation()) > PARTICLE_VIEW_DISTANCE * PARTICLE_VIEW_DISTANCE) continue;

                int points = 10;
                for (int i = 0; i < points; i++) {
                    double angle = 2 * Math.PI * i / points;
                    viewer.spawnParticle(Particle.DUST, spot.getX() + Math.cos(angle) * 0.5, spot.getY() + 0.1,
                            spot.getZ() + Math.sin(angle) * 0.5, 1, 0, 0, 0, 0, dust);
                }
                drawLine(viewer, dust, spot.getX(), spot.getY(), spot.getZ(), spot.getX(), spot.getY() + 1.8, spot.getZ());
            }
        }
    }

    /** Outlines the bounds polygon in white: an upright marker at each point and lines between them in order. */
    private void drawBounds(Player viewer, Stadium stadium) {
        List<Location> points = stadium.bounds;
        if (points.isEmpty() || !sameWorld(points.get(0), viewer.getLocation())) return;

        Particle.DustOptions dust = new Particle.DustOptions(Color.WHITE, 1.2f);
        int count = points.size();
        for (int i = 0; i < count; i++) {
            Location a = points.get(i);
            double ax = a.getBlockX() + 0.5;
            double ay = a.getBlockY() + 0.1;
            double az = a.getBlockZ() + 0.5;
            drawLine(viewer, dust, 1.0, ax, ay, az, ax, ay + 2, az); // marker so single points show up

            // Lines run 1 -> 2 -> 3 ...; the shape only closes (last -> first) once there are 3 or more points.
            boolean hasNext = i + 1 < count || count >= 3;
            if (!hasNext) continue;
            Location b = points.get((i + 1) % count);
            drawLine(viewer, dust, 1.0, ax, ay, az, b.getBlockX() + 0.5, b.getBlockY() + 0.1, b.getBlockZ() + 0.5);
        }
    }

    /** Outlines the goal box (floor, roof and the four upright edges) in the team's colour, for corners set so far. */
    private void drawGoal(Player viewer, Stadium stadium, Team team) {
        Location[] corners = stadium.goals.get(team);
        World world = viewer.getWorld();

        boolean[] set = new boolean[Stadium.GOAL_CORNERS];
        boolean near = false;
        int baseY = Integer.MAX_VALUE;
        for (int i = 0; i < Stadium.GOAL_CORNERS; i++) {
            Location c = corners[i];
            if (c == null || c.getWorld() == null || !c.getWorld().equals(world)) continue;
            set[i] = true;
            baseY = Math.min(baseY, c.getBlockY());
            if (c.distanceSquared(viewer.getLocation()) <= PARTICLE_VIEW_DISTANCE * PARTICLE_VIEW_DISTANCE) near = true;
        }
        if (!near) return;

        double bottom = baseY;
        double top = baseY + stadium.goalHeight(team);
        Particle.DustOptions dust = new Particle.DustOptions(Color.fromRGB(team.color.value()), 1.2f);

        for (int i = 0; i < Stadium.GOAL_CORNERS; i++) {
            if (!set[i]) continue;
            double x = corners[i].getBlockX() + 0.5;
            double z = corners[i].getBlockZ() + 0.5;
            drawLine(viewer, dust, x, bottom, z, x, top, z); // upright edge

            int next = (i + 1) % Stadium.GOAL_CORNERS;
            if (!set[next]) continue;
            double nx = corners[next].getBlockX() + 0.5;
            double nz = corners[next].getBlockZ() + 0.5;
            drawLine(viewer, dust, x, bottom, z, nx, bottom, nz); // floor edge
            drawLine(viewer, dust, x, top, z, nx, top, nz);       // roof edge
        }
    }

    /** Marks the centre point (where the ball is placed) with a yellow ring on the ground and a beam above it. */
    private void drawCenter(Player viewer, Stadium stadium) {
        if (!stadium.hasCenter() || !stadium.center.getWorld().equals(viewer.getWorld())) return;
        Location c = stadium.center;
        if (c.distanceSquared(viewer.getLocation()) > PARTICLE_VIEW_DISTANCE * PARTICLE_VIEW_DISTANCE) return;

        Particle.DustOptions dust = new Particle.DustOptions(Color.YELLOW, 1.2f);
        double y = c.getY() + 0.1;
        int points = 16;
        for (int i = 0; i < points; i++) {
            double angle = 2 * Math.PI * i / points;
            viewer.spawnParticle(Particle.DUST, c.getX() + Math.cos(angle), y, c.getZ() + Math.sin(angle),
                    1, 0, 0, 0, 0, dust);
        }
        drawLine(viewer, dust, c.getX(), c.getY(), c.getZ(), c.getX(), c.getY() + 3, c.getZ());
    }

    private void drawLine(Player viewer, Particle.DustOptions dust,
                          double x1, double y1, double z1, double x2, double y2, double z2) {
        drawLine(viewer, dust, PARTICLE_SPACING, x1, y1, z1, x2, y2, z2);
    }

    /** Dust points along a line, skipping the ones too far from the viewer to be seen anyway. */
    private void drawLine(Player viewer, Particle.DustOptions dust, double spacing,
                          double x1, double y1, double z1, double x2, double y2, double z2) {
        double length = Math.sqrt((x2 - x1) * (x2 - x1) + (y2 - y1) * (y2 - y1) + (z2 - z1) * (z2 - z1));
        int steps = (int) Math.max(1, Math.min(MAX_POINTS_PER_EDGE, Math.ceil(length / spacing)));
        Location eye = viewer.getLocation();
        double limit = PARTICLE_VIEW_DISTANCE * PARTICLE_VIEW_DISTANCE;
        for (int i = 0; i <= steps; i++) {
            double t = (double) i / steps;
            double x = x1 + (x2 - x1) * t;
            double y = y1 + (y2 - y1) * t;
            double z = z1 + (z2 - z1) * t;
            double dx = x - eye.getX();
            double dy = y - eye.getY();
            double dz = z - eye.getZ();
            if (dx * dx + dy * dy + dz * dz > limit) continue;
            viewer.spawnParticle(Particle.DUST, x, y, z, 1, 0, 0, 0, 0, dust);
        }
    }

    private Team parseTeam(String text) {
        if (text.equalsIgnoreCase("red")) return Team.RED;
        if (text.equalsIgnoreCase("blue")) return Team.BLUE;
        return null;
    }

    private Stadium requireStadium(Player player, String[] args, String sub) {
        if (args.length < 2) {
            error(player, "Usage: /stadium " + sub + " <name>");
            return null;
        }
        Stadium stadium = get(args[1]);
        if (stadium == null) {
            error(player, "No stadium called " + args[1] + ".");
        }
        return stadium;
    }

    /** The stadium this player is currently editing, or null. */
    private Stadium editing(Player player) {
        String last = lastEdited.get(player.getUniqueId());
        return last == null ? null : stadiums.get(last);
    }

    /** Which stadium a command applies to, and where its own arguments start in args. */
    private record Target(Stadium stadium, int next) { }

    /**
     * The stadium name is optional: if the command has at least {@code ownArgs} + 1 arguments, args[1] is the stadium
     * name; otherwise the stadium the player is editing is used. Counting arguments (rather than guessing from the
     * text) means a typo in a name is reported instead of silently editing a different stadium.
     */
    private Target target(Player player, String[] args, String sub, int ownArgs) {
        if (args.length >= 2 + ownArgs) {
            Stadium named = get(args[1]);
            if (named == null) {
                error(player, "No stadium called " + args[1] + ".");
                return null;
            }
            return new Target(named, 2);
        }
        Stadium current = editing(player);
        if (current == null) {
            error(player, "You aren't editing a stadium. Use /stadium edit <name> first, or put the stadium name after /stadium " + sub + ".");
            return null;
        }
        return new Target(current, 1);
    }

    private Component statusLine(String label, String value) {
        Component line = Component.text(" - " + label + ": ", NamedTextColor.GRAY);
        return value == null
                ? line.append(Component.text("not set", NamedTextColor.RED))
                : line.append(Component.text(value, NamedTextColor.GREEN));
    }

    private String describe(Location l) {
        return String.format("%.1f, %.1f, %.1f in %s", l.getX(), l.getY(), l.getZ(), l.getWorld().getName());
    }

    private List<String> filter(List<String> options, String prefix) {
        return options.stream().filter(o -> o.toLowerCase().startsWith(prefix.toLowerCase())).toList();
    }

    private void error(Player player, String message) {
        player.sendMessage(Component.text(message, NamedTextColor.RED));
    }

    // ------------------------------------------------------------------ saving

    private void save() {
        YamlConfiguration yaml = new YamlConfiguration();
        for (Stadium stadium : stadiums.values()) {
            String path = "stadiums." + stadium.name.toLowerCase();
            yaml.set(path + ".name", stadium.name);
            yaml.set(path + ".confirmed", stadium.confirmed);
            yaml.set(path + ".approval", stadium.approval.name());
            if (stadium.reviewedBy != null) yaml.set(path + ".reviewed-by", stadium.reviewedBy.toString());
            if (stadium.reviewerName != null) yaml.set(path + ".reviewer-name", stadium.reviewerName);
            if (stadium.reviewNote != null) yaml.set(path + ".review-note", stadium.reviewNote);
            if (stadium.resultUnseen) yaml.set(path + ".result-unseen", true);
            if (stadium.owner != null) yaml.set(path + ".owner", stadium.owner.toString());
            if (stadium.builder != null) yaml.set(path + ".builder", stadium.builder);
            for (Map.Entry<UUID, String> editor : stadium.editors.entrySet()) {
                yaml.set(path + ".editors." + editor.getKey(), editor.getValue());
            }
            if (stadium.block != null) yaml.set(path + ".block", stadium.block.name());
            writeLocation(yaml, path + ".center", stadium.center);
            writeLocation(yaml, path + ".stands", stadium.stands);
            stadium.region.write(yaml, path);
            for (int i = 0; i < stadium.bounds.size(); i++) {
                writeLocation(yaml, path + ".bounds." + (i + 1), stadium.bounds.get(i));
            }
            for (Team team : Team.values()) {
                Location[] spots = stadium.positions.get(team);
                for (int i = 0; i < Stadium.POSITIONS_PER_TEAM; i++) {
                    writeLocation(yaml, path + ".positions." + team.name().toLowerCase() + "." + (i + 1), spots[i]);
                }
            }
            for (Team team : Team.values()) {
                Location[] corners = stadium.goals.get(team);
                String goalPath = path + ".goals." + team.name().toLowerCase();
                for (int i = 0; i < Stadium.GOAL_CORNERS; i++) {
                    writeLocation(yaml, goalPath + ".pos" + (i + 1), corners[i]);
                }
                yaml.set(goalPath + ".height", stadium.goalHeight(team));
            }
        }
        try {
            plugin.getDataFolder().mkdirs();
            yaml.save(file);
        } catch (IOException e) {
            plugin.getLogger().log(Level.SEVERE, "Could not save stadiums.yml", e);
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
            Stadium stadium = new Stadium(yaml.getString(path + ".name", key));
            // Stadiums saved before confirming existed count as finished, so they don't suddenly show particles.
            stadium.confirmed = yaml.getBoolean(path + ".confirmed", true);
            // Stadiums saved before reviews existed are grandfathered in as approved, so nothing disappears on update.
            String approvalText = yaml.getString(path + ".approval");
            stadium.approval = Stadium.Approval.APPROVED;
            if (approvalText != null) {
                try {
                    stadium.approval = Stadium.Approval.valueOf(approvalText);
                } catch (IllegalArgumentException e) {
                    plugin.getLogger().warning("Bad approval state for stadium " + key + "; it needs reviewing again.");
                    stadium.approval = Stadium.Approval.DRAFT;
                }
            }
            String reviewer = yaml.getString(path + ".reviewed-by");
            if (reviewer != null) {
                try {
                    stadium.reviewedBy = UUID.fromString(reviewer);
                } catch (IllegalArgumentException ignored) {
                    // leave it unset
                }
            }
            stadium.reviewerName = yaml.getString(path + ".reviewer-name");
            stadium.reviewNote = yaml.getString(path + ".review-note");
            stadium.resultUnseen = yaml.getBoolean(path + ".result-unseen", false);
            String ownerText = yaml.getString(path + ".owner");
            if (ownerText != null) {
                try {
                    stadium.owner = UUID.fromString(ownerText);
                } catch (IllegalArgumentException e) {
                    plugin.getLogger().warning("Bad owner id for stadium " + key + "; it can be claimed again.");
                }
            }
            stadium.builder = yaml.getString(path + ".builder");
            ConfigurationSection editorSection = yaml.getConfigurationSection(path + ".editors");
            if (editorSection != null) {
                for (String id : editorSection.getKeys(false)) {
                    try {
                        stadium.editors.put(UUID.fromString(id), editorSection.getString(id, id));
                    } catch (IllegalArgumentException ignored) {
                        // skip a corrupt entry
                    }
                }
            }
            String blockName = yaml.getString(path + ".block");
            if (blockName != null) {
                Material block = Material.matchMaterial(blockName);
                if (block != null && block.isBlock() && block.isItem()) stadium.block = block;
            }
            stadium.center = readLocation(yaml, path + ".center");
            stadium.stands = readLocation(yaml, path + ".stands");
            stadium.region.read(yaml, path);
            for (Team team : Team.values()) {
                Location[] spots = stadium.positions.get(team);
                for (int i = 0; i < Stadium.POSITIONS_PER_TEAM; i++) {
                    spots[i] = readLocation(yaml, path + ".positions." + team.name().toLowerCase() + "." + (i + 1));
                }
            }
            for (int i = 1; i <= Stadium.MAX_BOUNDS_POINTS; i++) {
                Location point = readLocation(yaml, path + ".bounds." + i);
                if (point == null) break;
                stadium.bounds.add(point);
            }
            for (Team team : Team.values()) {
                String goalPath = path + ".goals." + team.name().toLowerCase();
                Location[] corners = stadium.goals.get(team);
                for (int i = 0; i < Stadium.GOAL_CORNERS; i++) {
                    corners[i] = readLocation(yaml, goalPath + ".pos" + (i + 1));
                }
                stadium.goalHeights.put(team, yaml.getDouble(goalPath + ".height", Stadium.DEFAULT_GOAL_HEIGHT));
            }
            stadiums.put(key.toLowerCase(), stadium);
        }
        plugin.getLogger().info("Loaded " + stadiums.size() + " stadium(s).");
    }

    private void writeLocation(YamlConfiguration yaml, String path, Location l) {
        if (l == null || l.getWorld() == null) return;
        yaml.set(path + ".world", l.getWorld().getName());
        yaml.set(path + ".x", l.getX());
        yaml.set(path + ".y", l.getY());
        yaml.set(path + ".z", l.getZ());
        yaml.set(path + ".yaw", l.getYaw());
        yaml.set(path + ".pitch", l.getPitch());
    }

    private Location readLocation(YamlConfiguration yaml, String path) {
        String worldName = yaml.getString(path + ".world");
        if (worldName == null) return null;
        World world = Bukkit.getWorld(worldName);
        if (world == null) world = BuildWorldSupport.ensureLoaded(worldName);
        if (world == null) {
            plugin.getLogger().warning("World '" + worldName + "' isn't loaded; skipping " + path);
            return null;
        }
        return new Location(world,
                yaml.getDouble(path + ".x"), yaml.getDouble(path + ".y"), yaml.getDouble(path + ".z"),
                (float) yaml.getDouble(path + ".yaw"), (float) yaml.getDouble(path + ".pitch"));
    }
}
