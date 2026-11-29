package dev.gclab.core;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * A synthetic slice of what a Minecraft server tick actually does, reduced to
 * the allocation patterns that matter: per-entity position math, per-chunk
 * block-id counting, and per-tick packet fan-out.
 *
 * Both implementations compute the same answer. Only the second one is allowed
 * to allocate in steady state.
 */
public final class Workload {

    public record Entity(double x, double y, double z, double vx, double vy, double vz) {}

    public static final int ENTITIES = 4096;
    public static final int CHUNKS = 512;
    public static final int BLOCKS_PER_CHUNK = 4096;
    public static final int VIEWERS = 64;

    private final Entity[] entities;
    private final int[] blockIds;
    private final int[] viewerIds;

    public Workload(long seed) {
        java.util.Random r = new java.util.Random(seed);
        entities = new Entity[ENTITIES];
        for (int i = 0; i < ENTITIES; i++) {
            entities[i] = new Entity(r.nextDouble() * 1000, r.nextDouble() * 384,
                    r.nextDouble() * 1000, r.nextGaussian() * 0.2,
                    r.nextGaussian() * 0.1, r.nextGaussian() * 0.2);
        }
        blockIds = new int[CHUNKS * BLOCKS_PER_CHUNK];
        for (int i = 0; i < blockIds.length; i++) blockIds[i] = r.nextInt(512);
        viewerIds = new int[VIEWERS];
        for (int i = 0; i < VIEWERS; i++) viewerIds[i] = 1000 + i;
    }

    /** Baseline: mirrors ordinary object-per-operation code. */
    public double baseline() {
        double checksum = 0;

        List<Vec3> positions = new ArrayList<>(ENTITIES);
        for (Entity e : entities) {
            Vec3 p = new Vec3(e.x(), e.y(), e.z());
            Vec3 v = new Vec3(e.vx(), e.vy(), e.vz());
            Vec3 moved = p.add(v).scale(0.98);
            positions.add(moved);
        }
        for (Vec3 p : positions) checksum += p.x() + p.y() * 3 + p.z() * 7;

        Map<Integer, Integer> counts = new HashMap<>();
        for (int id : blockIds) counts.merge(id, 1, Integer::sum);
        for (Map.Entry<Integer, Integer> en : counts.entrySet()) {
            checksum += en.getKey() * 0.5 + en.getValue();
        }

        for (int viewer : viewerIds) {
            List<short[]> payload = new ArrayList<>();
            for (int i = 0; i < 8; i++) payload.add(new short[]{(short) (viewer + i), (short) i});
            for (short[] p : payload) checksum += p[0] + p[1];
        }

        return checksum;
    }

    /** Optimized: same result, zero steady-state allocation. */
    private final Vec3Buffer scratchPos = new Vec3Buffer(ENTITIES);
    private final IntIntCounter counts = new IntIntCounter(512);
    private final ShortList payload = new ShortList(8 * 2);

    public double optimized() {
        double checksum = 0;

        scratchPos.clear();
        for (Entity e : entities) {
            double nx = (e.x() + e.vx()) * 0.98;
            double ny = (e.y() + e.vy()) * 0.98;
            double nz = (e.z() + e.vz()) * 0.98;
            scratchPos.add(nx, ny, nz);
        }
        for (int i = 0, n = scratchPos.size(); i < n; i++) {
            checksum += scratchPos.getX(i) + scratchPos.getY(i) * 3 + scratchPos.getZ(i) * 7;
        }

        // Counter is reused; it is sized for 512 distinct ids and never grows here.
        counts.clear();
        for (int id : blockIds) counts.add(id, 1);
        checksum += counts.checksum();

        for (int viewer : viewerIds) {
            payload.clear();
            for (int i = 0; i < 8; i++) {
                payload.add((short) (viewer + i));
                payload.add((short) i);
            }
            for (int i = 0, n = payload.size(); i < n; i++) checksum += payload.get(i);
        }

        return checksum;
    }
}
