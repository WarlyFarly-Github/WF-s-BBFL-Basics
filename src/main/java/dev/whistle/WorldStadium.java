package dev.whistle;

import org.bukkit.Location;

import java.util.List;
import java.util.UUID;
import java.util.function.UnaryOperator;

/**
 * What every kind of stadium (football, Smash, One-Bounce, Color Cover, Hot Potato) offers so it can be copied into
 * the Stadium World: its stadium area ({@link Region}) and a way to move every location it owns.
 */
interface WorldStadium {

    String stadiumName();

    /** "Football", "Slam", "One-Bounce", "Color Cover" or "Hot Potato". */
    String kind();

    /** The command word for this kind: "stadium", "slamstadium", "obstadium", "ccstadium" or "hpstadium". */
    String command();

    Region region();

    /** A separate stadium with the same settings and points, to be relocated into a generated copy. */
    WorldStadium copy();

    UUID ownerId();

    boolean isConfirmed();

    boolean isApproved();

    /** What the stadium still needs before it can be played (empty when finished). */
    List<String> missingParts();

    /**
     * Replaces every location the stadium owns (bounds, goals, spawns, positions...) with what the mapper returns for it.
     * The mapper is never given null and must not return null. The stadium area (pos1/pos2) is not touched.
     */
    void relocate(UnaryOperator<Location> mapper);
}
