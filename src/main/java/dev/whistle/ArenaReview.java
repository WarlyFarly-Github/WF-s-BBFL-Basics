package dev.whistle;

import net.kyori.adventure.text.Component;
import net.kyori.adventure.text.format.NamedTextColor;
import net.kyori.adventure.text.format.TextDecoration;
import org.bukkit.Bukkit;
import org.bukkit.entity.Player;
import org.bukkit.plugin.java.JavaPlugin;

import java.util.List;
import java.util.Map;
import java.util.UUID;

/**
 * The submit / approve / reject steps for one kind of minigame stadium (Smash, One-Bounce, Color Cover, Hot Potato),
 * shared so each /xxstadium command behaves exactly like /stadium does for football stadiums.
 */
final class ArenaReview {

    private static final int MAX_NOTE_LENGTH = 200;

    private final JavaPlugin plugin;
    private final DiscordAnnouncer discord;
    private final String type;    // "Smash"
    private final String command; // "smashstadium"

    ArenaReview(JavaPlugin plugin, String type, String command) {
        this.plugin = plugin;
        this.discord = new DiscordAnnouncer(plugin);
        this.type = type;
        this.command = command;
    }

    static boolean isReviewer(Player player) {
        return player.hasPermission("wfsbbfl.stadium.review") || player.hasPermission("wfsbbfl.stadium.admin");
    }

    /** Any change takes a stadium out of the approved list until a reviewer has looked at it again. */
    void reset(Review review) {
        review.reset();
    }

    String ownerName(Review review) {
        if (review.owner == null) return "unknown";
        String name = Bukkit.getOfflinePlayer(review.owner).getName();
        return name != null ? name : review.owner.toString();
    }

    void submit(Player player, String name, Review review, boolean confirmed, List<String> missing, Runnable save) {
        if (review.status == Stadium.Approval.APPROVED) {
            error(player, name + " is already approved.");
            return;
        }
        if (review.status == Stadium.Approval.PENDING) {
            error(player, name + " is already waiting for a reviewer.");
            return;
        }
        if (!confirmed) {
            error(player, "Use /" + command + " confirm " + name + " first: stadiums are submitted once they are locked.");
            return;
        }
        if (!missing.isEmpty()) {
            error(player, name + " isn't finished yet. Still missing: " + String.join(", ", missing) + ".");
            return;
        }
        review.status = Stadium.Approval.PENDING;
        review.note = null;
        save.run();
        player.sendMessage(Component.text("Submitted " + name + " for review. Until a reviewer decides you can still try it with "
                + "/testmatch " + testWord() + " " + name + ".", NamedTextColor.GREEN));
        for (Player online : Bukkit.getOnlinePlayers()) {
            if (!isReviewer(online) || online.equals(player)) continue;
            online.sendMessage(Component.text(player.getName() + " submitted the " + type + " stadium " + name
                    + " for review. Use /stadium pending to see the queue.", NamedTextColor.GOLD));
        }
        discord.stadiumReview("submitted-message", Map.of("type", type, "player", player.getName(), "stadium", name,
                "builder", player.getName()));
    }

    void approve(Player reviewer, String name, Review review, boolean confirmed, List<String> missing, Runnable save) {
        if (!isReviewer(reviewer)) {
            error(reviewer, "Only stadium reviewers can approve stadiums.");
            return;
        }
        if (!reviewer.hasPermission("wfsbbfl.stadium.admin") && reviewer.getUniqueId().equals(review.owner)) {
            error(reviewer, "You can't approve your own stadium. Ask another reviewer.");
            return;
        }
        if (review.status == Stadium.Approval.APPROVED) {
            error(reviewer, name + " is already approved.");
            return;
        }
        if (!confirmed) {
            error(reviewer, name + " is still being edited. Wait until it has been confirmed.");
            return;
        }
        if (!missing.isEmpty()) {
            error(reviewer, name + " isn't finished (still missing: " + String.join(", ", missing) + ").");
            return;
        }
        review.status = Stadium.Approval.APPROVED;
        review.reviewerName = reviewer.getName();
        review.note = null;
        save.run();
        reviewer.sendMessage(Component.text("Approved " + name + ". It can now be used in games.", NamedTextColor.GREEN));
        if (announceDecisions()) {
            discord.stadiumReview("approved-message", Map.of("type", type, "reviewer", reviewer.getName(), "stadium", name,
                    "builder", ownerName(review), "player", ownerName(review)));
        }
        Player owner = review.owner == null ? null : Bukkit.getPlayer(review.owner);
        if (owner != null) {
            owner.sendMessage(Component.text("Your " + type + " stadium " + name + " was approved by " + reviewer.getName()
                    + ". It can now be used in games!", NamedTextColor.GREEN, TextDecoration.BOLD));
        }
    }

    void reject(Player reviewer, String name, Review review, String note, Runnable save) {
        if (!isReviewer(reviewer)) {
            error(reviewer, "Only stadium reviewers can reject stadiums.");
            return;
        }
        if (note.length() > MAX_NOTE_LENGTH) {
            error(reviewer, "The reason can be at most " + MAX_NOTE_LENGTH + " characters.");
            return;
        }
        if (review.status == Stadium.Approval.REJECTED) {
            error(reviewer, name + " was already rejected.");
            return;
        }
        review.status = Stadium.Approval.REJECTED;
        review.reviewerName = reviewer.getName();
        review.note = note.isEmpty() ? null : note;
        save.run();
        reviewer.sendMessage(Component.text("Rejected " + name + ". It can't be used in games"
                + (note.isEmpty() ? " (tip: add a reason after the name so the builder knows what to fix)." : "."), NamedTextColor.YELLOW));
        if (announceDecisions()) {
            discord.stadiumReview("rejected-message", Map.of("type", type, "reviewer", reviewer.getName(), "stadium", name,
                    "builder", ownerName(review), "player", ownerName(review),
                    "reason", note.isEmpty() ? "No reason given." : note));
        }
        Player owner = review.owner == null ? null : Bukkit.getPlayer(review.owner);
        if (owner != null) {
            owner.sendMessage(Component.text("Your " + type + " stadium " + name + " needs changes before it can be used in games"
                    + " (reviewed by " + reviewer.getName() + ")" + (note.isEmpty() ? "." : ": " + note), NamedTextColor.RED));
            owner.sendMessage(Component.text("Use /" + command + " edit " + name + ", fix it, then /" + command + " confirm and /"
                    + command + " submit.", NamedTextColor.YELLOW));
        }
    }

    /** Whether who may test this stadium: its creator, anyone with the type's editing permission, or a reviewer. */
    boolean canTest(Player player, UUID owner, String editPermission) {
        return player.hasPermission(editPermission) || isReviewer(player) || player.getUniqueId().equals(owner);
    }

    String reviewParseNote(String[] args) {
        return args.length > 2 ? String.join(" ", java.util.Arrays.copyOfRange(args, 2, args.length)).trim() : "";
    }

    private boolean announceDecisions() {
        return plugin.getConfig().getBoolean("stadium-review.announce-decisions", true);
    }

    /** The word after /testmatch for this type. */
    private String testWord() {
        return switch (type) {
            case "Smash" -> "smash";
            case "One-Bounce" -> "onebounce";
            case "Color Cover" -> "colorcover";
            default -> "hotpotato";
        };
    }

    private void error(Player player, String message) {
        player.sendMessage(Component.text(message, NamedTextColor.RED));
    }
}
