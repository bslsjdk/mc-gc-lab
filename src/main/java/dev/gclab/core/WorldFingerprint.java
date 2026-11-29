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
 * <p>So this prints, for every loaded entity, the block it occupies, whether it
 * thinks it is on the ground, and its bounding box to the millimetre. Two runs of the
 * same world with the same seed, the same tick count and the same load must produce
 * the same list; if a cache changed a collision result, an entity ends up in a
 * different block and the lists diverge. Real terrain — stairs, slabs, fences, water,
 * caves — is what makes that divergence likely, which is why the parity job builds an
 * obstacle field instead of using superflat.
 *
 * <p><b>The UUID is deliberately not printed.</b> {@code /summon} mints a random
 * UUID per entity, so it differs between two otherwise identical runs, and an earlier
 * version of this class sorted by it — which made the two lists differ in every line
 * and reported a parity failure that was purely an artefact of the fingerprint. The
 * rows are sorted by their own content instead, which is stable and also puts any
 * real difference next to the line it disagrees with.
 */
public final class WorldFingerprint {

    private WorldFingerprint() {}

    /** One line per entity, sorted by content, plus a count and checksum line. */
    public static void dump(Iterable<ServerLevel> levels) {
        List<String> rows = new ArrayList<>();
        long sum = 0;
        int count = 0;

        for (ServerLevel level : levels) {
            for (Entity e : level.getAllEntities()) {
                BlockPos p = e.blockPosition();
                AABB box = e.getBoundingBox();
                String row = String.format(Locale.ROOT,
                        "%s %d %d %d onGround=%s box=%.3f,%.3f,%.3f,%.3f,%.3f,%.3f",
                        e.getType().toShortString(),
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