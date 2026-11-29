package dev.gclab.core;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import net.minecraft.core.BlockPos;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.phys.AABB;

/**
 * Behavioural fingerprint of the world, printed at shutdown.
 *
 * <p>The allocation A/B proves an optimization is <em>fast</em>. It does not prove
 * it is <em>right</em>. A memo that returns the wrong shape still allocates nothing
 * — it just makes entities stand in the wrong place, and a superflat world would
 * never notice because every block there is a full cube.
 *
 * <p>So this prints, for every loaded entity, the block it occupies and whether it
 * thinks it is on the ground. Both are integers. Two runs of the same world with the
 * same seed, the same tick count and the same entity order must produce the same
 * list; if a cache changed a collision result, an entity ends up in a different
 * block and the lists diverge. Real terrain — stairs, slabs, fences, water, caves —
 * is what makes that divergence likely, which is why the parity job runs on a normal
 * world instead of superflat.
 *
 * <p>Sorted by UUID so chunk iteration order cannot make two identical runs look
 * different.
 */
public final class WorldFingerprint {

    private WorldFingerprint() {}

    /** One line per entity, sorted, plus a checksum line. */
    public static void dump(Iterable<ServerLevel> levels) {
        List<String> rows = new ArrayList<>();
        long sum = 0;
        int count = 0;

        for (ServerLevel level : levels) {
            for (Entity e : level.getAllEntities()) {
                BlockPos p = e.blockPosition();
                AABB box = e.getBoundingBox();
                String row = String.format(Locale.ROOT,
                        "%s %s %d %d %d onGround=%s box=%.3f,%.3f,%.3f,%.3f,%.3f,%.3f",
                        e.getUUID(), e.getType().toShortString(),
                        p.getX(), p.getY(), p.getZ(), e.onGround(),
                        box.minX, box.minY, box.minZ, box.maxX, box.maxY, box.maxZ);
                rows.add(row);
                sum = sum * 31 + p.getX() * 73856093L + p.getY() * 19349663L + p.getZ() * 83492791L;
                sum = sum * 31 + (e.onGround() ? 1 : 0);
                count++;
            }
        }

        rows.sort(String::compareTo);
        for (String row : rows) {
            System.out.println("[gclab] fp " + row);
        }
        System.out.println("[gclab] fpcount " + count + " checksum " + sum);
    }
}