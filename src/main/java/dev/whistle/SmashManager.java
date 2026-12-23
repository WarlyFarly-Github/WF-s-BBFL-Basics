package dev.whistle;

import io.papermc.paper.scoreboard.numbers.NumberFormat;
import net.kyori.adventure.bossbar.BossBar;
import net.kyori.adventure.text.Component;
import net.kyori.adventure.text.format.NamedTextColor;
import net.kyori.adventure.text.format.TextDecoration;
import net.kyori.adventure.title.Title;
import org.bukkit.Bukkit;
import org.bukkit.GameMode;
import org.bukkit.Location;
import org.bukkit.Material;
import org.bukkit.NamespacedKey;
import org.bukkit.entity.Entity;
import org.bukkit.entity.Player;
import org.bukkit.entity.SulfurCube;
import org.bukkit.event.EventHandler;
import org.bukkit.event.Listener;
import org.bukkit.event.block.Action;
import org.bukkit.event.inventory.InventoryClickEvent;
import org.bukkit.event.player.PlayerDropItemEvent;
import org.bukkit.event.player.PlayerInteractEvent;
import org.bukkit.event.player.PlayerSwapHandItemsEvent;
import org.bukkit.event.player.PlayerMoveEvent;
import org.bukkit.event.player.PlayerQuitEvent;
import org.bukkit.inventory.EquipmentSlot;
import org.bukkit.inventory.ItemStack;
import org.bukkit.inventory.meta.ItemMeta;
import org.bukkit.persistence.PersistentDataType;
import org.bukkit.plugin.java.JavaPlugin;
import org.bukkit.scheduler.BukkitTask;
import org.bukkit.scoreboard.Criteria;
import org.bukkit.scoreboard.DisplaySlot;
import org.bukkit.scoreboard.Objective;
import org.bukkit.scoreboard.Score;
import org.bukkit.scoreboard.Scoreboard;
import org.bukkit.util.Vector;

import java.time.Duration;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

/**
 * Slam (the classes are still named Smash): players take turns hitting the ball against the target wall of a smash stadium. After a hit the ball has to
 * reach the wall; nobody may hit it twice in a row; any mistake, including stealing the ball from someone right next
 * to it, is a warning. Each warning is a letter of SLAM on the scoreboard; spelling the whole word puts you out. The last player left wins.
 */
final class SmashManager implements Listener {

    static final int MAX_PLAYERS = 10;

    private static final int FIRST_COUNTDOWN_SECONDS = 5;
    private static final int SERVE_COUNTDOWN_SECONDS = 3;
    private static final double STEAL_RADIUS = 2.5;     // someone this close (and closer than you) is being stolen from
    private static final int TAP_WINDOW_TICKS = 10;      // the same player may keep tapping the ball within half a second
    private static final double TRIGGER_TOLERANCE = 0.25; // the wall counts a little before the ball's edge touches it
    private static final int WALL_TIMEOUT_TICKS = 160;  // 8 seconds for a hit ball to reach the wall
    private static final int IDLE_RESET_TICKS = 400;    // a ball nobody touches for 20 seconds goes back to the middle
    private static final String WORD = "SLAM";
    private static final int TRAINING_WARNINGS = 2;
    private static final int STOP_SLOT = 5; // the red concrete, in the same slot as in the other training modes
    private static final int MAX_WARNINGS = WORD.length(); // one warning per letter
    private static final int STALL_GRACE_TICKS = 12;      // a fresh hit gets this long before it can count as stalled
    private static final int STALL_TICKS = 15;            // this long barely moving after a hit = the ball lost its momentum
    private static final double STALL_SPEED = 0.03;       // blocks per tick (sideways) under which the ball counts as stopped
    private static final int WALL_SOUND_COOLDOWN_TICKS = 4;


    // Hits and the wall are livelier in Smash than in football.
    private static final double HIT_LIFT = 0.65;               // a hit sends the ball up this much (football is 0.35)
    private static final double WALL_RECOIL_MIN = 0.45;        // share of the impact speed kept off the wall, even slow
    private static final double WALL_RECOIL_PER_SPEED = 0.35;  // extra share kept per block/tick of impact speed
    private static final double WALL_RECOIL_MAX = 0.95;        // the most that is ever kept
    private static final double WALL_RECOIL_MIN_SPEED = 0.30;  // the wall always pushes the ball back out at least this fast
    private static final double WALL_SLIDE_KEEP = 0.95;        // speed kept along the wall

    private enum Phase { COUNTDOWN, PLAY }

    private static final class Game {
        private final SmashStadium stadium;
        private final Set<UUID> alive = new LinkedHashSet<>();
        private final Set<UUID> everyone = new LinkedHashSet<>();
        private final Map<UUID, Location> origins = new HashMap<>();
        private final Map<UUID, GameMode> modes = new HashMap<>();
        private final Map<UUID, Integer> warnings = new HashMap<>();
        /** Team Slam only: each player's team (empty in free-for-all), and the letters each team shares. */
        private final Map<UUID, Match.Team> teams = new HashMap<>();
        private final Map<Match.Team, Integer> teamWarnings = new HashMap<>();
        private boolean teamGame;
        /** Slam Training: one player, counting the hits that reach the wall, with two strikes instead of the word. */
        private boolean training;
        private int hits;
        private ItemStack savedItem; // what was in the hotbar slot the red concrete takes
        private final Map<UUID, Long> lastHit = new HashMap<>();
        private final BossBar bar = BossBar.bossBar(Component.empty(), 1.0f, BossBar.Color.PURPLE, BossBar.Overlay.PROGRESS);
        private final Location spawn;
        private final Scoreboard board = Bukkit.getScoreboardManager().getNewScoreboard();
        private final Map<UUID, Scoreboard> previousBoards = new HashMap<>();
        private final Map<UUID, String> names = new HashMap<>();
        private SulfurCube ball;
        private Location lastCentre; // where the ball was last tick, so a fast ball can't skip over the trigger
        private UUID lastHitter;   // who hit the ball last (they can't hit it again straight away)
        private UUID pending;      // who hit it and hasn't had it reach the wall yet
        private long tick;       // never reset, so hit cooldowns keep working across countdowns
        private long phaseTicks;  // ticks since this countdown began
        private long pendingSince;
        private Location stallPrev;   // where the ball was last tick, for the "lost its momentum" check
        private int stalledTicks;     // consecutive ticks the hit ball has hardly moved
        private long lastWallSound;
        private long lastActivity;
        private Phase phase = Phase.COUNTDOWN;
        private int countdownLeft;
        private BukkitTask task;

        private Game(SmashStadium stadium) {
            this.stadium = stadium;
            this.spawn = stadium.centre();
        }
    }

    private final JavaPlugin plugin;
    private final MatchManager matches;
    private final SmashStadiums stadiums;
    private final Celebration celebration;
    private final NamespacedKey stopKey;
    private final Map<UUID, Game> byPlayer = new HashMap<>();
    private final List<Game> games = new ArrayList<>();

    SmashManager(JavaPlugin plugin, MatchManager matches, SmashStadiums stadiums, Celebration celebration) {
        this.plugin = plugin;
        this.celebration = celebration;
        this.matches = matches;
        this.stadiums = stadiums;
        this.stopKey = new NamespacedKey(plugin, "slam_training_stop");
    }

    /** The stadiums Slam Training can be played on. */
    List<SmashStadium> trainingStadiums() {
        return stadiums.all().stream().filter(s -> s.isComplete() && s.isApproved()).toList();
    }

    /** /training: Slam Training for one player on the chosen stadium. Returns a problem, or null once it has started. */
    String startTraining(Player player, String stadiumName) {
        SmashStadium stadium = stadiums.get(stadiumName);
        if (stadium == null || !stadium.isComplete() || !stadium.isApproved()) return "That stadium can't be used for training.";
        if (stadiumInUse(stadium)) return stadium.name + " is being used right now.";
        return start(List.of(player), true, stadium, false, true);
    }

    /** True while a game is being played on this stadium (it is only switched to its copy in the Stadium World once the game is over). */
    boolean stadiumInUse(SmashStadium stadium) {
        return games.stream().anyMatch(g -> g.stadium == stadium);
    }

    boolean isPlaying(UUID id) {
        return byPlayer.containsKey(id);
    }

    /** Where this player's game is played (for spectators in the minigames lobby), or null if they aren't playing. */
    MinigameArena arenaOf(UUID id) {
        Game game = byPlayer.get(id);
        if (game == null) return null;
        return new MinigameArena(game.spawn.clone().add(0, 3, 0),
                l -> !game.stadium.hasBounds() || game.stadium.boundsContain(l));
    }

    boolean ownsBall(Entity entity) {
        for (Game game : games) {
            if (game.ball != null && game.ball.equals(entity)) return true;
        }
        return false;
    }

    // ------------------------------------------------------------------ starting

    /** Starts a game for these players on a random finished smash stadium nobody is using. Returns a problem or null. */
    String start(List<Player> players) {
        return start(players, false);
    }

    /** With bypass (operators only, from /challenge bypass) the game can start with a single player. */
    String start(List<Player> players, boolean bypass) {
        return start(players, bypass, null, false, false);
    }

    /** Team Slam: two random teams, each sharing its letters. */
    String startTeams(List<Player> players, boolean bypass) {
        return start(players, bypass, null, true, false);
    }

    /**
     * /testmatch smash <stadium>: the player tries one stadium on their own, whether or not it is approved yet.
     * Returns a problem, or null once the game has started.
     */
    String test(Player player, String stadiumName) {
        SmashStadium stadium = stadiums.get(stadiumName);
        if (stadium == null || !stadiums.canTest(player, stadium)) return "No Slam stadium of yours called " + stadiumName + ".";
        if (!stadium.isComplete()) return stadium.name + " isn't finished yet. Still missing: " + String.join(", ", stadium.missingParts()) + ".";
        return start(List.of(player), true, stadium, false, false);
    }

    /** The finished stadiums this player may try with /testmatch (their own, or any for a reviewer). */
    List<String> testableNames(Player player) {
        return stadiums.all().stream().filter(s -> s.isComplete() && stadiums.canTest(player, s)).map(s -> s.name).toList();
    }

    /** Starts Smash, optionally forced onto one stadium (a test game: it plays even if the stadium isn't approved yet). */
    private String start(List<Player> players, boolean bypass, SmashStadium forced, boolean teamGame,
                         boolean training) {
        List<Player> ready = players.stream()
                .filter(p -> p.isOnline() && !matches.isInMatch(p.getUniqueId()) && !matches.isWatching(p.getUniqueId()))
                .toList();
        if (ready.size() < (bypass ? 1 : 2)) return "Slam needs at least 2 free players.";
        if (ready.size() > MAX_PLAYERS) return "Slam can have at most " + MAX_PLAYERS + " players.";

        List<SmashStadium> free = new ArrayList<>();
        for (SmashStadium stadium : forced != null ? List.of(forced) : stadiums.all()) {
            if (forced == null && !stadium.isApproved()) continue; // only approved stadiums are picked for real games
            if (stadium.isComplete() && games.stream().noneMatch(g -> g.stadium == stadium)) free.add(stadium);
        }
        if (free.isEmpty()) return "No finished slam stadium is free right now, so Slam can't start.";
        SmashStadium stadium = free.get(new java.util.Random().nextInt(free.size()));

        if (matches.stadiums().canCopy(stadium)) { // its own copy of the stadium first; then this runs again on it
            return matches.stadiums().prepare(stadium, ready, java.util.Map.of(), (copy, stillHere) -> {
                String problem = start(stillHere, bypass, copy, teamGame, training);
                if (problem != null) stillHere.forEach(p -> p.sendMessage(Component.text(problem, NamedTextColor.RED)));
            }, () -> { });
        }

        Game game = new Game(stadium);
        games.add(game);
        game.teamGame = teamGame;
        game.training = training;
        if (teamGame) {
            List<Player> shuffled = new ArrayList<>(ready);
            java.util.Collections.shuffle(shuffled);
            boolean redFirst = new java.util.Random().nextBoolean(); // who gets the extra player
            for (int i = 0; i < shuffled.size(); i++) {
                boolean red = (i % 2 == 0) == redFirst;
                game.teams.put(shuffled.get(i).getUniqueId(), red ? Match.Team.RED : Match.Team.BLUE);
            }
        }

        Location facing = stadium.wallMiddle();
        double radius = 2.5;
        for (int i = 0; i < ready.size(); i++) {
            Player p = ready.get(i);
            UUID id = p.getUniqueId();
            game.alive.add(id);
            game.everyone.add(id);
            game.origins.put(id, p.getLocation().clone());
            game.modes.put(id, p.getGameMode());
            byPlayer.put(id, game);
            game.names.put(id, p.getName());
            game.previousBoards.put(id, p.getScoreboard());
            p.setScoreboard(game.board);

            double angle = 2 * Math.PI * i / ready.size();
            Location spot = game.spawn.clone().add(Math.cos(angle) * radius, 0, Math.sin(angle) * radius);
            spot.setDirection(facing.toVector().subtract(spot.toVector()).setY(0));
            p.teleport(spot);
            p.setGameMode(GameMode.ADVENTURE);
            p.showBossBar(game.bar);
            if (training) {
                ItemStack old = p.getInventory().getItem(STOP_SLOT);
                game.savedItem = old == null ? null : old.clone();
                p.getInventory().setItem(STOP_SLOT, stopItem());
                p.sendMessage(Component.text("Slam Training on " + stadium.name + "! Hit the ball against the wall as often "
                        + "as you can. Two warnings and it's over. Right-click the red concrete to stop.", NamedTextColor.GREEN));
            } else p.sendMessage(Component.text("Slam has started on " + stadium.name + "! Hit the ball against the wall, "
                    + "but never twice in a row. " + (teamGame ? "Your team shares its letters." : "Last player standing wins."),
                    NamedTextColor.GREEN));
            if (teamGame) {
                Match.Team team = game.teams.get(id);
                p.sendMessage(Component.text("You are on the " + team.label + " team!", team.color, TextDecoration.BOLD));
            }
        }

        game.ball = matches.createBallEntity(game.spawn.clone().add(0, 1, 0),
                Component.text("Slam Ball", NamedTextColor.LIGHT_PURPLE, TextDecoration.BOLD), false);
        createSidebar(game);
        updateBar(game);
        beginCountdown(game, FIRST_COUNTDOWN_SECONDS);
        game.task = Bukkit.getScheduler().runTaskTimer(plugin, () -> tick(game), 1L, 1L);
        return null;
    }

    // ------------------------------------------------------------------ the countdown

    private void beginCountdown(Game game, int seconds) {
        game.phase = Phase.COUNTDOWN;
        game.countdownLeft = seconds;
        game.phaseTicks = 0;
        game.lastCentre = null;
        resetBall(game);
        announceCountdown(game);
    }

    private void announceCountdown(Game game) {
        game.bar.name(Component.text("Slam starts in " + game.countdownLeft, NamedTextColor.GREEN, TextDecoration.BOLD));
        Title title = Title.title(Component.text(String.valueOf(game.countdownLeft), NamedTextColor.GOLD, TextDecoration.BOLD),
                Component.text("Get ready...", NamedTextColor.GRAY),
                Title.Times.times(Duration.ZERO, Duration.ofMillis(900), Duration.ofMillis(100)));
        for (Player p : players(game)) {
            p.showTitle(title);
            p.playSound(p.getLocation(), "block.note_block.harp", 1.0f, 1.0f); // the same ding as the football freezes
        }
    }

    private void endCountdown(Game game) {
        game.phase = Phase.PLAY;
        game.lastActivity = game.tick;
        game.ball.setGravity(true);
        updateBar(game);
        for (Player p : players(game)) p.playSound(p.getLocation(), "block.note_block.harp", 1.0f, 2.0f); // an octave up
    }

    // ------------------------------------------------------------------ the game loop

    private void tick(Game game) {
        game.tick++;
        if (game.ball == null || !game.ball.isValid()) {
            game.ball = matches.createBallEntity(game.spawn.clone().add(0, 1, 0),
                    Component.text("Slam Ball", NamedTextColor.LIGHT_PURPLE, TextDecoration.BOLD), false);
            if (game.phase == Phase.COUNTDOWN) game.ball.setGravity(false);
        }

        if (game.phase == Phase.COUNTDOWN) {
            game.ball.setGravity(false);
            game.ball.setVelocity(new Vector(0, 0, 0));
            game.phaseTicks++;
            if (game.phaseTicks % 20 == 0) {
                game.countdownLeft--;
                if (game.countdownLeft <= 0) endCountdown(game);
                else announceCountdown(game);
            }
            return;
        }

        Location centre = ballCentre(game);

        // Before the serve (and after a reset) the ball only moves when punched: undo any nudge.
        if (game.lastHitter == null && game.pending == null) {
            Vector still = game.ball.getVelocity();
            if (still.getX() != 0 || still.getZ() != 0) game.ball.setVelocity(new Vector(0, still.getY(), 0));
        }

        // The wall is checked before the bounds, so a ball that reaches the wall near the edge of the bounds still counts.
        boolean hitWall = bounceOffWall(game, centre);
        if (!hitWall && !game.stadium.boundsContain(centre)) {
            outOfBounds(game);
            return;
        }

        if (hitWall && game.tick - game.lastWallSound >= WALL_SOUND_COOLDOWN_TICKS) {
            game.lastWallSound = game.tick;
            for (Player p : players(game)) p.playSound(p.getLocation(), "block.note_block.bell", 1.0f, 1.2f);
        }

        if (game.pending != null) {
            if (hitWall) {
                game.pending = null; // that hit reached the wall, so it counts
                game.stalledTicks = 0;
                game.lastActivity = game.tick;
                String wall = "Wall hit!";
                if (game.training) {
                    wall += " " + ++game.hits;
                    updateSidebar(game);
                    updateBar(game);
                }
                for (Player p : players(game)) p.sendActionBar(Component.text(wall, NamedTextColor.GREEN, TextDecoration.BOLD));
            } else if (game.tick - game.pendingSince > WALL_TIMEOUT_TICKS) {
                Player hitter = Bukkit.getPlayer(game.pending);
                if (hitter != null) fail(game, hitter, "the ball never reached the wall");
                else resetAndServe(game);
            } else if (lostMomentum(game, centre)) {
                // The ball has stopped rolling before it got anywhere near the wall: the hitter gets a letter.
                Player hitter = Bukkit.getPlayer(game.pending);
                if (hitter != null) fail(game, hitter, "the ball lost its momentum before it hit the wall");
                else resetAndServe(game);
            }
        } else if (game.tick - game.lastActivity > IDLE_RESET_TICKS) {
            game.lastHitter = null;
            broadcast(game, Component.text("Nobody hit the ball, so it goes back to the middle.", NamedTextColor.YELLOW));
            resetAndServe(game);
        }
    }

    /**
     * The wall trigger: when the ball reaches the line just in front of the wall it recoils strongly off it, and the
     * hit counts as reaching the wall. Returns true if it did.
     */
    private boolean bounceOffWall(Game game, Location centre) {
        SmashStadium stadium = game.stadium;
        Location previous = game.lastCentre;
        game.lastCentre = centre.clone();

        // The trigger sits just in front of the blocks: the ball's real half width plus the block face.
        double ballHalfWidth = Math.max(game.ball.getBoundingBox().getWidthX(), game.ball.getBoundingBox().getWidthZ()) / 2.0;
        double trigger = SmashStadium.triggerDistance(ballHalfWidth);
        double front = stadium.frontDistance(centre);

        // Normally the ball is in the trigger zone. A hard punch can move it right across the zone in one tick,
        // so also check whether it crossed the trigger line since the last tick.
        double edge = trigger + TRIGGER_TOLERANCE; // the ball may be stopped by the blocks a hair before the line
        boolean inZone = stadium.inTriggerZone(centre, edge);
        Location crossing = null;
        if (!inZone && previous != null && previous.getWorld().equals(centre.getWorld())) {
            double before = stadium.frontDistance(previous);
            if (before > edge && front <= edge) {
                double t = (before - edge) / (before - front);
                Location point = previous.clone().add(centre.clone().subtract(previous).toVector().multiply(t));
                if (stadium.alongWall(point)) crossing = point;
            }
        }
        if (!inZone && crossing == null) return false;

        double[] normal = stadium.frontNormal(); // pointing away from the wall, into the arena
        double nx = normal[0];
        double nz = normal[1];

        // The ball's velocity, or how far it actually moved this tick if the server reports it as (nearly) still.
        Vector v = game.ball.getVelocity();
        if (Math.hypot(v.getX(), v.getZ()) < 0.01 && previous != null && previous.getWorld().equals(centre.getWorld())) {
            v = centre.clone().subtract(previous).toVector();
        }
        double intoPitch = v.getX() * nx + v.getZ() * nz;
        // (A ball already stopped by the blocks, or sliding along the wall, still counts as reaching it.)

        // A strong recoil: the ball keeps most of a hard hit and is always pushed clearly back out.
        double impact = Math.max(0, -intoPitch);
        double restitution = Math.min(WALL_RECOIL_MAX, WALL_RECOIL_MIN + WALL_RECOIL_PER_SPEED * impact);
        double bounce = Math.max(impact * restitution, WALL_RECOIL_MIN_SPEED);
        double slideX = v.getX() - intoPitch * nx;
        double slideZ = v.getZ() - intoPitch * nz;
        Vector bounced = new Vector(
                slideX * WALL_SLIDE_KEEP + nx * bounce,
                v.getY(),
                slideZ * WALL_SLIDE_KEEP + nz * bounce);

        // Put it back just in front of the trigger so it doesn't trigger again straight away: at the point where it
        // crossed the line if it skipped over, otherwise pushed out from where it is.
        Location target = game.ball.getLocation();
        if (crossing != null) {
            target.add(crossing.getX() - centre.getX() + nx * MatchManager.WALL_INSET, crossing.getY() - centre.getY(),
                    crossing.getZ() - centre.getZ() + nz * MatchManager.WALL_INSET);
        } else {
            double push = trigger + MatchManager.WALL_INSET - front;
            target.add(nx * push, 0, nz * push);
        }
        game.ball.teleport(target);
        game.ball.setVelocity(bounced);
        game.lastCentre = null; // it moved, so don't compare the next tick with the old spot
        return true;
    }

    /**
     * Whether a hit ball that hasn't reached the wall has run out of momentum: after a short grace period it has hardly
     * moved sideways for a while, and isn't still rising or falling through the air.
     */
    private boolean lostMomentum(Game game, Location centre) {
        Location previous = game.stallPrev;
        game.stallPrev = centre.clone();
        if (game.tick - game.pendingSince < STALL_GRACE_TICKS || previous == null || !previous.getWorld().equals(centre.getWorld())) {
            game.stalledTicks = 0;
            return false;
        }
        double sideways = Math.hypot(centre.getX() - previous.getX(), centre.getZ() - previous.getZ());
        double vertical = Math.abs(centre.getY() - previous.getY());
        // Only a ball resting on something counts as stopped (one hanging at the top of its arc is still moving).
        if (sideways < STALL_SPEED && vertical < 0.02 && game.ball.isOnGround()) game.stalledTicks++;
        else game.stalledTicks = 0;
        return game.stalledTicks >= STALL_TICKS;
    }

    private void outOfBounds(Game game) {
        for (Player p : players(game)) {
            p.sendActionBar(Component.text("Out of bounds!", NamedTextColor.YELLOW, TextDecoration.BOLD));
        }
        if (game.pending != null) {
            // The hit never reached the wall before leaving the stadium.
            Player hitter = Bukkit.getPlayer(game.pending);
            if (hitter != null) {
                fail(game, hitter, "the ball left the stadium before reaching the wall");
                return;
            }
        }
        resetAndServe(game);
    }

    /** Called by the match code when a player hits a ball; returns after applying (or refusing) the hit. */
    void onHit(Player player, Vector velocity) {
        UUID id = player.getUniqueId();
        Game game = byPlayer.get(id);
        if (game == null || !game.alive.contains(id) || game.phase != Phase.PLAY) return;
        // Double, triple, ... taps are fine as long as each comes within half a second of the last.
        long previousHit = game.lastHit.getOrDefault(id, -1000L);
        boolean tap = id.equals(game.lastHitter) && game.tick - previousHit <= TAP_WINDOW_TICKS;
        game.lastHit.put(id, game.tick);
        game.lastActivity = game.tick;

        // Hitting it again after that half second, with nobody else in between: a letter, and a new serve.
        if (!game.training && id.equals(game.lastHitter) && !tap) {
            fail(game, player, "you hit the ball twice in a row");
            return;
        }

        // Stealing it from someone who was right next to it, or hitting it before it reached the wall: a warning.
        // (A tap on your own ball is neither.)
        Location centre = ballCentre(game);
        boolean serve = game.lastHitter == null && game.pending == null;
        if (!serve && !tap) {
            double mine = player.getLocation().distance(centre);
            // Stealing the ball is only a warning while 3 or more players are left; with 2 left it is allowed.
            for (UUID otherId : game.alive.size() > 2 ? game.alive : Set.<UUID>of()) {
                if (otherId.equals(id) || sameTeam(game, id, otherId)) continue;
                Player other = Bukkit.getPlayer(otherId);
                if (other == null || !other.getWorld().equals(centre.getWorld())) continue;
                double theirs = other.getLocation().distance(centre);
                if (theirs <= STEAL_RADIUS && theirs < mine) {
                    if (warn(game, player, "you stole the ball from " + other.getName())) return;
                    break;
                }
            }
            if (game.pending != null && !game.pending.equals(id)) {
                if (warn(game, player, "you hit the ball before it reached the wall")) return;
            }
        }

        velocity.setY(HIT_LIFT); // Smash hits send the ball higher than a football kick
        game.ball.setVelocity(velocity);
        game.pending = id;
        game.pendingSince = game.tick;
        game.lastHitter = id;
        game.stalledTicks = 0;
        game.stallPrev = null;
    }

    /** Gives a warning (the next letter of SLAM). Returns true if that completed the word and put the player out. */
    private boolean warn(Game game, Player player, String reason) {
        Match.Team team = game.teams.get(player.getUniqueId());
        int count = team != null ? game.teamWarnings.merge(team, 1, Integer::sum)
                : game.warnings.merge(player.getUniqueId(), 1, Integer::sum);
        updateSidebar(game);
        if (game.training) {
            if (count >= TRAINING_WARNINGS) {
                eliminate(game, player, reason);
                return true;
            }
            player.sendMessage(Component.text("Warning " + strikes(count) + ": " + reason + ". One more and it's over.",
                    NamedTextColor.RED, TextDecoration.BOLD));
            return false;
        }
        if (count >= MAX_WARNINGS && team != null) {
            eliminateTeam(game, team, player.getName() + ": " + reason);
            return true;
        }
        if (count >= MAX_WARNINGS) {
            eliminate(game, player, "spelled " + WORD + " (" + reason + ")");
            return true;
        }
        player.sendMessage(Component.text("Warning " + letters(count) + ": " + reason + ". Spell " + WORD + " and you're out.",
                NamedTextColor.RED, TextDecoration.BOLD));
        String got = team != null ? " got the " + team.label + " team a letter: " : " got a warning: ";
        broadcastExcept(game, player, Component.text(player.getName() + got + letters(count), NamedTextColor.YELLOW));
        return false;
    }

    /** A fault that ends the rally: the player gets a letter and, if still in, the ball is served again. */
    private void fail(Game game, Player player, String reason) {
        if (!warn(game, player, reason)) resetAndServe(game); // eliminate() already serves again
    }

    // ------------------------------------------------------------------ the scoreboard

    /** The letters earned so far, with a * for each one left: two warnings give "SL**". */
    private static String letters(int warnings) {
        int shown = Math.min(warnings, WORD.length());
        return WORD.substring(0, shown) + "*".repeat(WORD.length() - shown);
    }

    /** Slam Training's warnings, with no word: "**", then "X*", then "XX". */
    private static String strikes(int warnings) {
        int shown = Math.min(warnings, TRAINING_WARNINGS);
        return "X".repeat(shown) + "*".repeat(TRAINING_WARNINGS - shown);
    }

    private void createSidebar(Game game) {
        Objective objective = game.board.registerNewObjective("slam", Criteria.DUMMY,
                Component.text(game.training ? "Slam Training" : WORD, NamedTextColor.LIGHT_PURPLE, TextDecoration.BOLD));
        objective.numberFormat(NumberFormat.blank()); // no red score numbers beside the names
        objective.setDisplaySlot(DisplaySlot.SIDEBAR);
        updateSidebar(game);
    }

    /** One line per player, such as "WarlyFarly: SL**". Players who are out stay listed, greyed out. */
    private void updateSidebar(Game game) {
        Objective objective = game.board.getObjective("slam");
        if (objective == null) return;
        int line = game.everyone.size();
        List<UUID> order = new ArrayList<>(game.everyone);
        if (game.teamGame) order.sort(java.util.Comparator.comparing(game.teams::get)); // teammates listed together
        for (UUID id : order) {
            String name = game.names.get(id);
            Score score = objective.getScore(name);
            score.setScore(line--);
            Match.Team team = game.teams.get(id);
            int count = team != null ? game.teamWarnings.getOrDefault(team, 0) : game.warnings.getOrDefault(id, 0);
            score.customName(Component.text(name + ": " + (game.training ? strikes(count) : letters(count)),
                    !game.alive.contains(id) ? NamedTextColor.DARK_GRAY : team != null ? team.color : NamedTextColor.WHITE));
        }
        if (game.training) {
            Score hits = objective.getScore("#hits");
            hits.setScore(0);
            hits.customName(Component.text("Hits: " + game.hits, NamedTextColor.GREEN));
        }
    }

    // ------------------------------------------------------------------ out and finished

    private void eliminate(Game game, Player player, String reason) {
        UUID id = player.getUniqueId();
        if (!game.alive.contains(id)) return;
        if (game.training) {
            finishTraining(game, player, reason);
            return;
        }
        game.alive.remove(id);
        updateSidebar(game);
        byPlayer.remove(id);
        release(game, player);
        if (game.pending != null && game.pending.equals(id)) game.pending = null;
        if (id.equals(game.lastHitter)) game.lastHitter = null;

        Component message = Component.text(player.getName() + " is out: " + reason + ".", NamedTextColor.RED, TextDecoration.BOLD);
        player.sendMessage(Component.text("You are out: " + reason + ".", NamedTextColor.RED, TextDecoration.BOLD));
        broadcast(game, message);

        if (decided(game)) {
            finish(game);
        } else {
            updateBar(game);
            if (game.alive.size() == 2) {
                broadcast(game, Component.text("Only 2 players left: stealing the ball is no longer a warning.",
                        NamedTextColor.YELLOW, TextDecoration.BOLD));
            }
            resetAndServe(game);
        }
    }

    private void finishTraining(Game game, Player player, String reason) {
        if (game.task != null) game.task.cancel();
        if (game.ball != null) game.ball.remove();
        game.alive.clear();
        byPlayer.remove(player.getUniqueId());
        games.remove(game);
        release(game, player);
        player.sendMessage(Component.text("Slam Training over (" + reason + "): " + game.hits + " hit" + (game.hits == 1 ? "" : "s") + ".",
                NamedTextColor.GOLD, TextDecoration.BOLD));
    }

    /** A team that spelled SLAM goes out together. */
    private void eliminateTeam(Game game, Match.Team team, String reason) {
        broadcast(game, Component.text("The " + team.label + " team spelled " + WORD + " and is out! (" + reason + ")",
                team.color, TextDecoration.BOLD));
        for (Player p : players(game)) {
            UUID id = p.getUniqueId();
            if (game.teams.get(id) != team) continue;
            game.alive.remove(id);
            byPlayer.remove(id);
            release(game, p);
        }
        finish(game); // there are only two teams, so the game is over
    }

    /** Whether only one player (or, in Team Slam, one team) is left. */
    private boolean decided(Game game) {
        if (!game.teamGame) return game.alive.size() <= 1;
        return game.alive.stream().map(game.teams::get).distinct().count() <= 1;
    }

    private boolean sameTeam(Game game, UUID a, UUID b) {
        return game.teamGame && game.teams.get(a) == game.teams.get(b);
    }

    private void resetAndServe(Game game) {
        game.pending = null;
        game.lastHitter = null;
        game.stalledTicks = 0;
        game.stallPrev = null;
        beginCountdown(game, SERVE_COUNTDOWN_SECONDS);
    }

    private void finish(Game game) {
        if (game.task != null) game.task.cancel();
        if (game.ball != null) game.ball.remove();

        Player winner = null;
        for (UUID id : game.alive) {
            Player p = Bukkit.getPlayer(id);
            if (p != null) winner = p;
        }
        Component message = winner != null
                ? Component.text(winner.getName() + " wins Slam!", NamedTextColor.GOLD, TextDecoration.BOLD)
                : Component.text("Slam ended with no winner.", NamedTextColor.YELLOW);
        List<Player> winners = new ArrayList<>();
        if (game.teamGame) {
            winners.addAll(players(game));
            if (!winners.isEmpty()) {
                Match.Team team = game.teams.get(winners.get(0).getUniqueId());
                message = Component.text(team.label + " team wins Team Slam!", team.color, TextDecoration.BOLD);
            }
        }
        List<Player> everyone = new ArrayList<>();
        for (UUID id : game.everyone) {
            Player p = Bukkit.getPlayer(id);
            if (p == null) continue;
            everyone.add(p);
            p.sendMessage(message);
            if (game.alive.contains(id)) release(game, p);
        }
        for (UUID id : game.alive) byPlayer.remove(id);
        game.alive.clear();
        games.remove(game);

        // "You won!", fireworks around the winner (once they are back where they were), and the level up sound.
        if (game.teamGame) celebration.finish(everyone, winners);
        else celebration.finish(everyone, winner);
    }

    /** Puts a player back: their old game mode and the place they were before. */
    private void release(Game game, Player player) {
        player.hideBossBar(game.bar);
        if (game.training) player.getInventory().setItem(STOP_SLOT, game.savedItem);
        Scoreboard previous = game.previousBoards.get(player.getUniqueId());
        if (previous != null) player.setScoreboard(previous);
        GameMode mode = game.modes.get(player.getUniqueId());
        if (mode != null) player.setGameMode(mode);
        Location origin = game.origins.get(player.getUniqueId());
        if (origin != null) player.teleport(origin);
    }

    /** /match leave while playing Smash: you're out. Returns false if the player wasn't playing. */
    boolean leave(Player player) {
        Game game = byPlayer.get(player.getUniqueId());
        if (game == null) return false;
        eliminate(game, player, game.training ? "stopped" : "left the game");
        return true;
    }

    void shutdown() {
        for (Game game : new ArrayList<>(games)) {
            for (UUID id : new ArrayList<>(game.alive)) {
                Player p = Bukkit.getPlayer(id);
                if (p != null) release(game, p);
                byPlayer.remove(id);
            }
            game.alive.clear();
            if (game.task != null) game.task.cancel();
            if (game.ball != null) game.ball.remove();
        }
        games.clear();
    }

    @EventHandler
    public void onQuit(PlayerQuitEvent event) {
        leave(event.getPlayer());
    }

    /** Everyone is frozen in place (but can look around) during the countdowns. */
    @EventHandler
    public void onMove(PlayerMoveEvent event) {
        Game game = byPlayer.get(event.getPlayer().getUniqueId());
        if (game == null || game.phase != Phase.COUNTDOWN) return;
        Location from = event.getFrom();
        Location to = event.getTo();
        if (from.getX() != to.getX() || from.getY() != to.getY() || from.getZ() != to.getZ()) {
            Location fixed = from.clone();
            fixed.setYaw(to.getYaw());
            fixed.setPitch(to.getPitch());
            event.setTo(fixed);
        }
    }

    // ------------------------------------------------------------------ the training stop item

    private ItemStack stopItem() {
        ItemStack item = new ItemStack(Material.RED_CONCRETE);
        ItemMeta meta = item.getItemMeta();
        meta.displayName(Component.text("Stop Training", NamedTextColor.RED, TextDecoration.BOLD)
                .decoration(TextDecoration.ITALIC, false));
        meta.getPersistentDataContainer().set(stopKey, PersistentDataType.BYTE, (byte) 1);
        item.setItemMeta(meta);
        return item;
    }

    private boolean isStopItem(ItemStack item) {
        return item != null && item.hasItemMeta() && item.getItemMeta().getPersistentDataContainer().has(stopKey);
    }

    @EventHandler
    public void onStopUse(PlayerInteractEvent event) {
        if (event.getHand() != EquipmentSlot.HAND || !isStopItem(event.getItem())) return;
        if (event.getAction() != Action.RIGHT_CLICK_AIR && event.getAction() != Action.RIGHT_CLICK_BLOCK) return;
        event.setCancelled(true); // the concrete is never placed
        Player player = event.getPlayer();
        Game game = byPlayer.get(player.getUniqueId());
        if (game != null && game.training) leave(player);
        else player.getInventory().setItem(event.getHand(), null); // left over from a session that is long gone
    }

    @EventHandler
    public void onStopDrop(PlayerDropItemEvent event) {
        if (isStopItem(event.getItemDrop().getItemStack())) event.setCancelled(true);
    }

    @EventHandler
    public void onStopSwap(PlayerSwapHandItemsEvent event) {
        if (isStopItem(event.getMainHandItem()) || isStopItem(event.getOffHandItem())) event.setCancelled(true);
    }

    @EventHandler
    public void onStopMove(InventoryClickEvent event) {
        Game game = byPlayer.get(event.getWhoClicked().getUniqueId());
        if (game == null || !game.training) return;
        if (isStopItem(event.getCurrentItem()) || event.getHotbarButton() == STOP_SLOT) event.setCancelled(true);
    }

    // ------------------------------------------------------------------ helpers

    private Location ballCentre(Game game) {
        return game.ball.getBoundingBox().getCenter().toLocation(game.ball.getWorld());
    }

    private void resetBall(Game game) {
        if (game.ball == null) return;
        game.ball.teleport(game.spawn.clone().add(0, 1, 0));
        game.ball.setGravity(false);
        game.ball.setVelocity(new Vector(0, 0, 0));
    }

    private void updateBar(Game game) {
        int left = game.alive.size();
        if (game.training) {
            game.bar.name(Component.text("Slam Training - " + game.hits + " hit" + (game.hits == 1 ? "" : "s"),
                    NamedTextColor.LIGHT_PURPLE, TextDecoration.BOLD));
            game.bar.progress(1.0f);
            return;
        }
        game.bar.name(Component.text((game.teamGame ? "Team Slam - " : "Slam - ") + left + " player" + (left == 1 ? "" : "s") + " left",
                NamedTextColor.LIGHT_PURPLE, TextDecoration.BOLD));
        game.bar.progress(Math.max(0.0f, Math.min(1.0f, left / (float) Math.max(1, game.everyone.size()))));
    }

    private List<Player> players(Game game) {
        List<Player> list = new ArrayList<>();
        for (UUID id : game.alive) {
            Player p = Bukkit.getPlayer(id);
            if (p != null) list.add(p);
        }
        return list;
    }

    private void broadcast(Game game, Component message) {
        for (UUID id : game.everyone) {
            Player p = Bukkit.getPlayer(id);
            if (p != null) p.sendMessage(message);
        }
    }

    private void broadcastExcept(Game game, Player except, Component message) {
        for (Player p : players(game)) {
            if (!p.equals(except)) p.sendMessage(message);
        }
    }
}
