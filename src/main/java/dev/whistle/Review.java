package dev.whistle;

import org.bukkit.configuration.file.YamlConfiguration;

import java.util.UUID;

/**
 * The review state of a Smash, One-Bounce, Color Cover or Hot Potato stadium (football stadiums keep the same
 * fields on {@link Stadium} itself). Only APPROVED stadiums are picked for games; anyone allowed to edit the stadium,
 * and every reviewer, can test it with /testmatch.
 */
final class Review {

    Stadium.Approval status = Stadium.Approval.DRAFT;

    /** Who made it: told how the review went, and can't approve their own stadium (unless an admin). */
    UUID owner;
    String reviewerName;
    String note; // the reviewer's reason when rejected

    /** Any edit sends the stadium back to draft until a reviewer has looked at it again. */
    void reset() {
        status = Stadium.Approval.DRAFT;
        reviewerName = null;
        note = null;
    }

    void write(YamlConfiguration yaml, String path) {
        yaml.set(path + ".approval", status.name());
        if (owner != null) yaml.set(path + ".owner", owner.toString());
        if (reviewerName != null) yaml.set(path + ".reviewer-name", reviewerName);
        if (note != null) yaml.set(path + ".review-note", note);
    }

    /** Stadiums saved before reviews existed have no approval entry: they are grandfathered in as approved. */
    void read(YamlConfiguration yaml, String path) {
        status = Stadium.Approval.APPROVED;
        String text = yaml.getString(path + ".approval");
        if (text != null) {
            try {
                status = Stadium.Approval.valueOf(text);
            } catch (IllegalArgumentException e) {
                status = Stadium.Approval.DRAFT;
            }
        }
        String ownerText = yaml.getString(path + ".owner");
        if (ownerText != null) {
            try {
                owner = UUID.fromString(ownerText);
            } catch (IllegalArgumentException ignored) {
                // leave it unset
            }
        }
        reviewerName = yaml.getString(path + ".reviewer-name");
        note = yaml.getString(path + ".review-note");
    }
}
