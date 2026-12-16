package dev.whistle;

import net.kyori.adventure.key.Key;
import net.kyori.adventure.sound.Sound;
import net.kyori.adventure.text.Component;
import net.kyori.adventure.text.format.NamedTextColor;
import net.kyori.adventure.text.format.TextDecoration;
import net.kyori.adventure.title.Title;
import org.bukkit.Material;
import org.bukkit.NamespacedKey;
import org.bukkit.command.Command;
import org.bukkit.command.PluginCommand;
import org.bukkit.command.CommandSender;
import org.bukkit.entity.Player;
import org.bukkit.event.Event;
import org.bukkit.event.EventHandler;
import org.bukkit.event.Listener;
import org.bukkit.event.block.Action;
import org.bukkit.event.player.PlayerInteractEvent;
import org.bukkit.inventory.ItemStack;
import org.bukkit.inventory.meta.ItemMeta;
import org.bukkit.persistence.PersistentDataType;
import org.bukkit.plugin.java.JavaPlugin;

import java.util.HashMap;
import java.util.Map;
import java.util.UUID;

public final class WFsBBFLBasics extends JavaPlugin implements Listener {

    private NamespacedKey whistleKey;
    private MatchManager matches;
    private MinigamesLobbyManager minigamesLobby;
    private QuickMatchManager quickMatches;
    private LeaderboardManager leaderboard;
    private BuildersGuide buildersGuide;
    private SitManager sitManager;
    private StadiumWorld stadiumWorld;
    private final Map<UUID, Long> lastBlown = new HashMap<>();

    @Override
    public void onEnable() {
        // Writes config.yml on first run and adds any missing default settings to an existing one (lobbies are kept).
        saveDefaultConfig();
        getConfig().options().copyDefaults(true);
        saveConfig();

        whistleKey = new NamespacedKey(this, "whistle");
        getServer().getPluginManager().registerEvents(this, this);
        getServer().getPluginManager().registerEvents(new BuildWorldSupport(this), this); // BuildWorld worlds: loading, unloads, the ball

        getServer().getPluginManager().registerEvents(new VoidRescue(this), this);

        // The Stadium World has to exist before any stadium file is read: moved stadiums have locations in it.
        stadiumWorld = new StadiumWorld(this);
        getServer().getPluginManager().registerEvents(stadiumWorld, this);

        PluginCommand basicsCommand = getCommand("bbflbasics");
        if (basicsCommand != null) {
            BasicsCommand basics = new BasicsCommand(this);
            basicsCommand.setExecutor(basics);
            basicsCommand.setTabCompleter(basics);
        }

        StadiumManager stadiums = new StadiumManager(this, stadiumWorld);
        getServer().getPluginManager().registerEvents(stadiums, this);
        PluginCommand stadiumCommand = getCommand("stadium");
        if (stadiumCommand != null) {
            stadiumCommand.setExecutor(stadiums);
            stadiumCommand.setTabCompleter(stadiums);
        }

        matches = new MatchManager(this, stadiums);
        stadiumWorld.setInUse("Football", s -> s instanceof Stadium football && matches.stadiumInUse(football));
        matches.setWhistle(this::createWhistle);
        getServer().getPluginManager().registerEvents(matches, this);
        sitManager = new SitManager(this, matches);
        getServer().getPluginManager().registerEvents(sitManager, this);
        PluginCommand sitCommand = getCommand("sit");
        if (sitCommand != null) sitCommand.setExecutor(sitManager);
        PluginCommand matchCommand = getCommand("match");
        if (matchCommand != null) {
            matchCommand.setExecutor(matches);
            matchCommand.setTabCompleter(matches);
        }
        PluginCommand testMatchCommand = getCommand("testmatch"); // same handler: /testmatch create starts a private test match
        if (testMatchCommand != null) {
            testMatchCommand.setExecutor(matches);
            testMatchCommand.setTabCompleter(matches);
        }

        leaderboard = new LeaderboardManager(this);
        matches.setLeaderboard(leaderboard);
        getServer().getPluginManager().registerEvents(leaderboard, this);
        PluginCommand leaderboardCommand = getCommand("leaderboard");
        if (leaderboardCommand != null) {
            leaderboardCommand.setExecutor(leaderboard);
            leaderboardCommand.setTabCompleter(leaderboard);
        }

        SpectatorManager spectators = new SpectatorManager(this, matches);
        matches.setSpectators(spectators);
        getServer().getPluginManager().registerEvents(spectators, this);

        SmashStadiums smashStadiums = new SmashStadiums(this, stadiumWorld);
        PluginCommand smashStadiumCommand = getCommand("slamstadium");
        if (smashStadiumCommand != null) {
            smashStadiumCommand.setExecutor(smashStadiums);
            smashStadiumCommand.setTabCompleter(smashStadiums);
        }
        Celebration celebration = new Celebration(this);
        getServer().getPluginManager().registerEvents(celebration, this);
        matches.setCelebration(celebration);

        GoalAchievements achievements = new GoalAchievements(this, leaderboard, celebration);
        leaderboard.setAchievements(achievements);
        getServer().getPluginManager().registerEvents(achievements, this);
        PluginCommand achievementsCommand = getCommand("achievements");
        if (achievementsCommand != null) achievementsCommand.setExecutor(achievements);

        SmashManager smash = new SmashManager(this, matches, smashStadiums, celebration);
        matches.setSmash(smash);
        stadiumWorld.setInUse("Slam", s -> s instanceof SmashStadium arena && smash.stadiumInUse(arena));
        getServer().getPluginManager().registerEvents(smash, this);

        OneBounceStadiums oneBounceStadiums = new OneBounceStadiums(this, stadiumWorld);
        PluginCommand oneBounceStadiumCommand = getCommand("obstadium");
        if (oneBounceStadiumCommand != null) {
            oneBounceStadiumCommand.setExecutor(oneBounceStadiums);
            oneBounceStadiumCommand.setTabCompleter(oneBounceStadiums);
        }

        OneBounceManager oneBounce = new OneBounceManager(this, matches, oneBounceStadiums, celebration);
        matches.setOneBounce(oneBounce);
        stadiumWorld.setInUse("One-Bounce", s -> s instanceof OneBounceStadium arena && oneBounce.stadiumInUse(arena));
        getServer().getPluginManager().registerEvents(oneBounce, this);

        ColorCoverStadiums colorCoverStadiums = new ColorCoverStadiums(this, stadiumWorld);
        PluginCommand colorCoverStadiumCommand = getCommand("ccstadium");
        if (colorCoverStadiumCommand != null) {
            colorCoverStadiumCommand.setExecutor(colorCoverStadiums);
            colorCoverStadiumCommand.setTabCompleter(colorCoverStadiums);
        }

        ColorCoverManager colorCover = new ColorCoverManager(this, matches, colorCoverStadiums, celebration);
        matches.setColorCover(colorCover);
        stadiumWorld.setInUse("Color Cover", s -> s instanceof ColorCoverStadium arena && colorCover.stadiumInUse(arena));
        getServer().getPluginManager().registerEvents(colorCover, this);

        HotPotatoStadiums hotPotatoStadiums = new HotPotatoStadiums(this, stadiumWorld);
        PluginCommand hotPotatoStadiumCommand = getCommand("hpstadium");
        if (hotPotatoStadiumCommand != null) {
            hotPotatoStadiumCommand.setExecutor(hotPotatoStadiums);
            hotPotatoStadiumCommand.setTabCompleter(hotPotatoStadiums);
        }
        HotPotatoManager hotPotato = new HotPotatoManager(this, matches, hotPotatoStadiums, celebration);
        matches.setHotPotato(hotPotato);
        stadiumWorld.setInUse("Hot Potato", s -> s instanceof HotPotatoStadium arena && hotPotato.stadiumInUse(arena));
        // /stadium pending lists the other kinds of stadium waiting for review too.
        stadiums.addPendingSource("Slam", "slam", "slamstadium", smashStadiums::pendingNames);
        stadiums.addPendingSource("One-Bounce", "onebounce", "obstadium", oneBounceStadiums::pendingNames);
        stadiums.addPendingSource("Color Cover", "colorcover", "ccstadium", colorCoverStadiums::pendingNames);
        stadiums.addPendingSource("Hot Potato", "hotpotato", "hpstadium", hotPotatoStadiums::pendingNames);
        getServer().getPluginManager().registerEvents(hotPotato, this);

        TrainingManager training = new TrainingManager(this, matches, stadiums, smash);
        PluginCommand trainingCommand = getCommand("training");
        if (trainingCommand != null) {
            trainingCommand.setExecutor(training);
            trainingCommand.setTabCompleter(training);
        }
        matches.setTraining(training);
        getServer().getPluginManager().registerEvents(training, this);

        RouletteManager roulette = new RouletteManager(this, matches);
        matches.setRoulette(roulette);
        getServer().getPluginManager().registerEvents(roulette, this);

        ChallengeManager challenges = new ChallengeManager(this, matches, smash, oneBounce, colorCover, hotPotato);
        getServer().getPluginManager().registerEvents(challenges, this);
        PluginCommand challengeCommand = getCommand("challenge");
        if (challengeCommand != null) {
            challengeCommand.setExecutor(challenges);
            challengeCommand.setTabCompleter(challenges);
        }

        TeamPrefixes prefixes = new TeamPrefixes(this);
        matches.setPrefixes(prefixes);
        PluginCommand prefixCommand = getCommand("setprefix");
        if (prefixCommand != null) {
            prefixCommand.setExecutor(prefixes);
            prefixCommand.setTabCompleter(prefixes);
        }

        LobbyManager lobbies = new LobbyManager(this);
        PluginCommand lobbyCommand = getCommand("setlobby");
        if (lobbyCommand != null) {
            lobbyCommand.setExecutor(lobbies);
            lobbyCommand.setTabCompleter(lobbies);
        }

        BuildersGuide buildersGuide = new BuildersGuide(this, stadiums, matches);
        this.buildersGuide = buildersGuide;
        stadiums.setGuide(buildersGuide);
        getServer().getPluginManager().registerEvents(buildersGuide, this);
        PluginCommand tutorialCommand = getCommand("tutorial");
        if (tutorialCommand != null) {
            tutorialCommand.setExecutor(buildersGuide);
            tutorialCommand.setTabCompleter(buildersGuide);
        }
        PluginCommand nextCommand = getCommand("next");
        if (nextCommand != null) nextCommand.setExecutor(buildersGuide);

        getServer().getPluginManager().registerEvents(new NavigatorManager(this, buildersGuide), this);

        minigamesLobby = new MinigamesLobbyManager(this, matches, challenges, lobbies);
        buildersGuide.setMinigamesLobby(minigamesLobby);
        matches.setMinigamesLobby(minigamesLobby);
        getServer().getPluginManager().registerEvents(minigamesLobby, this);
        PluginCommand minigamesLobbyCommand = getCommand("lobby");
        if (minigamesLobbyCommand != null) {
            minigamesLobbyCommand.setExecutor(minigamesLobby);
            minigamesLobbyCommand.setTabCompleter(minigamesLobby);
        }

        quickMatches = new QuickMatchManager(this, stadiums, matches, lobbies);
        matches.setQuickMatches(quickMatches);
        getServer().getPluginManager().registerEvents(quickMatches, this);
        PluginCommand voteCommand = getCommand("votematch");
        if (voteCommand != null) {
            voteCommand.setExecutor(quickMatches);
            voteCommand.setTabCompleter(quickMatches);
        }
    }

    @Override
    public void onDisable() {
        if (sitManager != null) sitManager.shutdown();
        if (buildersGuide != null) buildersGuide.shutdown();
        if (minigamesLobby != null) minigamesLobby.shutdown();
        if (quickMatches != null) quickMatches.shutdown();
        if (matches != null) matches.shutdown();
        if (stadiumWorld != null) stadiumWorld.shutdown();
        if (leaderboard != null) leaderboard.shutdown();
    }

    @Override
    public boolean onCommand(CommandSender sender, Command command, String label, String[] args) {
        // Only /whistle is handled here: any command without its own executor must not fall through and give a whistle.
        if (!command.getName().equalsIgnoreCase("whistle")) return false;
        if (!(sender instanceof Player player)) {
            sender.sendMessage(Component.text("Only players can use this command.", NamedTextColor.RED));
            return true;
        }
        if (!player.hasPermission("whistle.give")) {
            player.sendMessage(Component.text("You don't have permission to do that.", NamedTextColor.RED));
            return true;
        }

        Map<Integer, ItemStack> leftover = player.getInventory().addItem(createWhistle());
        leftover.values().forEach(item -> player.getWorld().dropItemNaturally(player.getLocation(), item));
        player.sendMessage(Component.text("You received the Whistle.", NamedTextColor.YELLOW));
        return true;
    }

    private ItemStack createWhistle() {
        ItemStack item = new ItemStack(Material.GOAT_HORN);
        ItemMeta meta = item.getItemMeta();

        // No instrument is set on purpose: a goat horn without one makes no sound.
        meta.displayName(Component.text("Whistle", NamedTextColor.YELLOW)
                .decorate(TextDecoration.BOLD)
                .decoration(TextDecoration.ITALIC, false));
        meta.setEnchantmentGlintOverride(true); // "enchanted" shimmer, no real enchantments
        meta.getPersistentDataContainer().set(whistleKey, PersistentDataType.BYTE, (byte) 1);

        item.setItemMeta(meta);
        return item;
    }

    private boolean isWhistle(ItemStack item) {
        return item != null
                && item.getType() == Material.GOAT_HORN
                && item.hasItemMeta()
                && item.getItemMeta().getPersistentDataContainer().has(whistleKey, PersistentDataType.BYTE);
    }

    @EventHandler
    public void onUse(PlayerInteractEvent event) {
        if (event.getAction() != Action.RIGHT_CLICK_AIR && event.getAction() != Action.RIGHT_CLICK_BLOCK) return;
        if (event.getHand() == null || !isWhistle(event.getItem())) return;

        Player player = event.getPlayer();

        // Stop the goat horn's own sound from playing (block interactions still work).
        event.setUseItemInHand(Event.Result.DENY);

        // Goat horns have a 7 second cooldown; mirror it so the title can't be spammed.
        long now = System.currentTimeMillis();
        Long last = lastBlown.get(player.getUniqueId());
        if (last != null && now - last < 7000) return;
        lastBlown.put(player.getUniqueId(), now);

        // In a match (playing, refereeing or watching) the whistle is for that match only, and referees' whistles
        // pause and resume play. Anywhere else it is the normal server-wide whistle below.
        if (matches != null && matches.blowWhistle(player)) return;

        // Equivalent of:
        //   /title @a title {color:"yellow",text:"Whistle Blown!"}
        //   /title @a subtitle "by <user>"
        Title title = Title.title(
                Component.text("Whistle Blown!", NamedTextColor.YELLOW),
                Component.text("by " + player.getName()));
        getServer().showTitle(title);

        // Level-up sound for everyone, played at each player's own location.
        getServer().playSound(Sound.sound(Key.key("entity.player.levelup"), Sound.Source.PLAYER, 1.0f, 1.0f));
    }
}
