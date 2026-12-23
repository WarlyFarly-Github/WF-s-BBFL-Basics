package dev.whistle;

import org.bukkit.Location;

import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.function.UnaryOperator;

/**
 * A Color Cover arena, made with /ccstadium: a polygon (the bounds) that marks the area to be painted, and a spawn
 * point for each team. The floor inside the bounds, around the height of the spawn points, is what the teams fight over.
 */
final class ColorCoverStadium implements WorldStadium {

    static final int MIN_POINTS = 3;
    static final int MAX_BOUNDS_POINTS = 32;
    /** The bounding box of the bounds may cover at most this many columns, so scanning an arena never lags the server. */
    static final int MAX_BOX_AREA = 62_500; // 250 x 250

    final String name;

    /** The stadium area and where it was copied to in the Stadium World; see {@link StadiumWorld}. */
    final Region region = new Region();

    /** Review state: only approved stadiums are picked for games; see {@link Review}. */
    final Review review = new Review();

    @Override
    public boolean isApproved() {
        return review.status == Stadium.Approval.APPROVED;
    }

    @Override
    public String stadiumName() {
        return name;
    }

    @Override
    public String kind() {
        return "Color Cover";
    }

    @Override
    public String command() {
        return "ccstadium";
    }

    @Override
    public Region region() {
        return region;
    }

    @Override
    public UUID ownerId() {
        return review.owner;
    }

    @Override
    public boolean isConfirmed() {
        return confirmed;
    }

    @Override
    public ColorCoverStadium copy() {
        ColorCoverStadium copy = new ColorCoverStadium(name);
        copy.review.status = review.status;
        copy.review.owner = review.owner;
        copy.confirmed = confirmed;
        copy.bounds.addAll(bounds);
        copy.redSpawn = redSpawn;
        copy.blueSpawn = blueSpawn;
        return copy;
    }

    @Override
    public void relocate(UnaryOperator<Location> mapper) {
        bounds.replaceAll(mapper);
        if (redSpawn != null) redSpawn = mapper.apply(redSpawn);
        if (blueSpawn != null) blueSpawn = mapper.apply(blueSpawn);
    }
    Location redSpawn;
    Location blueSpawn;
    final List<Location> bounds = new ArrayList<>();
    /** Confirmed arenas are locked (no edits, no particles). New ones start unconfirmed, being edited. */
    boolean confirmed;

    ColorCoverStadium(String name) {
        this.name = name;
    }

    Location spawnOf(Match.Team team) {
        return team == Match.Team.RED ? redSpawn : blueSpawn;
    }

    boolean hasBounds() {
        return bounds.size() >= MIN_POINTS && bounds.get(0).getWorld() != null;
    }

    @Override
    public List<String> missingParts() {
        List<String> missing = new ArrayList<>();
        if (redSpawn == null || redSpawn.getWorld() == null) missing.add("red spawn (/ccstadium setspawn <stadium> red)");
        if (blueSpawn == null || blueSpawn.getWorld() == null) missing.add("blue spawn (/ccstadium setspawn <stadium> blue)");
        if (bounds.size() < MIN_POINTS) {
            missing.add("bounds with at least " + MIN_POINTS + " points (/ccstadium bounds <stadium> addpoint)");
            return missing;
        }
        if (!hasBounds()) {
            missing.add("bounds in a loaded world");
            return missing;
        }
        boolean sameWorld = true;
        for (Location point : bounds) {
            if (point.getWorld() == null || !point.getWorld().equals(bounds.get(0).getWorld())) sameWorld = false;
        }
        if (!sameWorld) {
            missing.add("bounds points that are all in the same world");
            return missing;
        }
        if (redSpawn != null && blueSpawn != null && redSpawn.getWorld() != null && blueSpawn.getWorld() != null) {
            if (!redSpawn.getWorld().equals(bounds.get(0).getWorld()) || !blueSpawn.getWorld().equals(bounds.get(0).getWorld())) {
                missing.add("both spawns in the same world as the bounds");
            } else {
                if (!boundsContain(centreOf(redSpawn))) missing.add("red spawn inside the bounds");
                if (!boundsContain(centreOf(blueSpawn))) missing.add("blue spawn inside the bounds");
            }
        }
        if (boxWidth() * boxDepth() > MAX_BOX_AREA) {
            missing.add("a smaller arena (the box around the bounds is " + boxWidth() + " x " + boxDepth()
                    + " blocks; the limit is " + MAX_BOX_AREA + " blocks in total)");
        }
        return missing;
    }

    boolean isComplete() {
        return missingParts().isEmpty();
    }

    /** The middle of the block, so a spawn is judged by the block it was set on. */
    static Location centreOf(Location block) {
        return new Location(block.getWorld(), block.getBlockX() + 0.5, block.getBlockY(), block.getBlockZ() + 0.5);
    }

    // ------------------------------------------------------------------ the bounds polygon

    int minX() {
        int min = Integer.MAX_VALUE;
        for (Location p : bounds) min = Math.min(min, p.getBlockX());
        return min;
    }

    int maxX() {
        int max = Integer.MIN_VALUE;
        for (Location p : bounds) max = Math.max(max, p.getBlockX());
        return max;
    }

    int minZ() {
        int min = Integer.MAX_VALUE;
        for (Location p : bounds) min = Math.min(min, p.getBlockZ());
        return min;
    }

    int maxZ() {
        int max = Integer.MIN_VALUE;
        for (Location p : bounds) max = Math.max(max, p.getBlockZ());
        return max;
    }

    int boxWidth() {
        return bounds.isEmpty() ? 0 : maxX() - minX() + 1;
    }

    int boxDepth() {
        return bounds.isEmpty() ? 0 : maxZ() - minZ() + 1;
    }

    /** The average of the bounds points: roughly the middle of the arena. */
    Location middle() {
        double x = 0;
        double z = 0;
        double y = 0;
        for (Location p : bounds) {
            x += p.getBlockX() + 0.5;
            z += p.getBlockZ() + 0.5;
            y += p.getBlockY();
        }
        int n = Math.max(1, bounds.size());
        return new Location(bounds.get(0).getWorld(), x / n, y / n, z / n);
    }

    /** Whether the point is inside the bounds polygon (half a block over the edge still counts). Height is ignored. */
    boolean boundsContain(Location point) {
        if (!hasBounds() || point.getWorld() == null || !bounds.get(0).getWorld().equals(point.getWorld())) return false;
        return contains(point.getX(), point.getZ());
    }

    /** As above, for plain coordinates (the world is assumed to be the arena's). */
    boolean contains(double px, double pz) {
        int n = bounds.size();
        if (n < MIN_POINTS) return false;
        double[] xs = new double[n];
        double[] zs = new double[n];
        for (int i = 0; i < n; i++) {
            xs[i] = bounds.get(i).getBlockX() + 0.5;
            zs[i] = bounds.get(i).getBlockZ() + 0.5;
        }
        for (int i = 0; i < n; i++) {
            int j = (i + 1) % n;
            if (distanceToSegment(px, pz, xs[i], zs[i], xs[j], zs[j]) <= 0.5) return true;
        }
        boolean inside = false;
        for (int i = 0, j = n - 1; i < n; j = i++) {
            boolean crosses = (zs[i] > pz) != (zs[j] > pz);
            if (crosses && px < (xs[j] - xs[i]) * (pz - zs[i]) / (zs[j] - zs[i]) + xs[i]) inside = !inside;
        }
        return inside;
    }

    /** Where the nearest bounds edge is, and which way is back inside (the normal points from the ball to the edge). */
    record BoundsHit(double x, double z, double nx, double nz, double distance) { }

    /** The nearest bounds edge to the point, or null if there are no bounds or the point is exactly on the edge. */
    BoundsHit nearestBoundsEdge(Location point) {
        if (!hasBounds()) return null;
        int n = bounds.size();
        double px = point.getX();
        double pz = point.getZ();

        double bestDistance = Double.MAX_VALUE;
        double bestX = 0;
        double bestZ = 0;
        for (int i = 0; i < n; i++) {
            int j = (i + 1) % n;
            double ax = bounds.get(i).getBlockX() + 0.5;
            double az = bounds.get(i).getBlockZ() + 0.5;
            double bx = bounds.get(j).getBlockX() + 0.5;
            double bz = bounds.get(j).getBlockZ() + 0.5;
            double dx = bx - ax;
            double dz = bz - az;
            double lengthSquared = dx * dx + dz * dz;
            double t = lengthSquared == 0 ? 0 : ((px - ax) * dx + (pz - az) * dz) / lengthSquared;
            t = Math.max(0, Math.min(1, t));
            double qx = ax + t * dx;
            double qz = az + t * dz;
            double distance = Math.hypot(px - qx, pz - qz);
            if (distance < bestDistance) {
                bestDistance = distance;
                bestX = qx;
                bestZ = qz;
            }
        }
        if (bestDistance < 1.0E-6) return null;
        return new BoundsHit(bestX, bestZ, (bestX - px) / bestDistance, (bestZ - pz) / bestDistance, bestDistance);
    }

    private static double distanceToSegment(double px, double pz, double ax, double az, double bx, double bz) {
        double dx = bx - ax;
        double dz = bz - az;
        double lengthSquared = dx * dx + dz * dz;
        double t = lengthSquared == 0 ? 0 : ((px - ax) * dx + (pz - az) * dz) / lengthSquared;
        t = Math.max(0, Math.min(1, t));
        return Math.hypot(px - (ax + t * dx), pz - (az + t * dz));
    }
}
