package dev.gclab.core;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import net.minecraft.core.BlockPos;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.phys.AABB;

/**
 * Fingerprint of the collision world, printed at shutdown.
 *
 * <p>The allocation A/B proves an optimization is <em>fast</em>. It does not prove
 * it is <em>right</em>, and a superflat world cannot even tell: every block there is
 * a full cube, so a memo that returned the wrong shape would still leave everything
 * in the same place.
 *
 * <p>The obvious check — compare every entity's block and bounding box — does not
 * work, and finding that out cost a CI run. Two reasons, both fatal:
 *
 * <ul>
 *   <li>{@code /summon} mints a random UUID per entity, so the rows cannot be keyed
 *       or ordered by identity between runs;
 *   <li>mob AI draws from a per-entity random source, so two identical worlds produce
 *       different wandering. The positions legitimately differ.
 * </ul>
 *
 * <p>So this fingerprints the thing the caches actually touch: the collision query
 * itself. For a deterministic grid of boxes over the obstacle field it prints how
 * many block collisions the query returns and whether the box is free. That is a pure
 * function of the block states — no randomness, no entity identity — and it is
 * computed through exactly the code path the three memos serve: {@code
 * getBlockCollisions} walks blocks, asks {@code Shapes.create(AABB)} for each block's
 * box, and {@code VoxelShape.move}s it into world space.
 *
 * <p>If a cache returned a wrong shape, a count changes. That is the whole test.
 */
public final class WorldFingerprint {

    /** Obstacle field half-extent, matching the terrain autotest. */
    private static final int REACH = 34;

    /** Sample step: dense enough to hit every ring of the obstacle field. */
    private static final int STEP = 3;

    private WorldFingerprint() {}

    public static void dump(Iterable<ServerLevel> levels) {
        List<String> rows = new ArrayList<>();
        long sum = 0;

        for (ServerLevel level : levels) {
            for (int x = -REACH; x <= REACH; x += STEP) {
                for (int z = -REACH; z <= REACH; z += STEP) {
                    // Two probes per column: the ground layer, where the obstacle
                    // field sits, and one block above it, where a stair's top half or
                    // a fence's post lives. Those are the non-cube shapes.
                    for (int dy = 0; dy <= 1; dy++) {
                        int y = -61 + dy;
                        String row = probe(level, x, y, z);
                        rows.add(row);
                        sum = sum * 31 + row.hashCode();
                    }
                }
            }
        }

        rows.sort(String::compareTo);
        for (String row : rows) {
            System.out.println("[gclab] fp " + row);
        }
        System.out.println("[gclab] fpcount " + rows.size() + " checksum " + sum);
    }

    /**
     * One deterministic collision query. The box is deflated slightly so it sits
     * strictly inside one block column and cannot straddle two; whole-block offsets
     * are then applied so the same shape is asked for at several integer positions,
     * which is the case the {@code VoxelShape.move} memo serves.
     */
    private static String probe(ServerLevel level, int x, int y, int z) {
        BlockPos pos = new BlockPos(x, y, z);
        boolean solid = !level.getBlockState(pos).isAir();

        AABB box = new AABB(x + 0.05, y + 0.05, z + 0.05, x + 0.95, y + 0.95, z + 0.95);
        int hits = count(level, box);
        int moved = count(level, box.move(1.0, 0.0, 0.0));
        int moved2 = count(level, box.move(0.0, 1.0, 0.0));
        boolean free = level.noCollision(null, box);

        return String.format(Locale.ROOT,
                "%d %d %d solid=%s hits=%d movedX=%d movedY=%d free=%s",
                x, y, z, solid, hits, moved, moved2, free);
    }

    private static int count(ServerLevel level, AABB box) {
        int n = 0;
        for (var ignored : level.getBlockCollisions(null, box)) {
            n++;
        }
        return n;
    }
}