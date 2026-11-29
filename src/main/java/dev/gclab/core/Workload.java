package dev.gclab.core;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * A synthetic slice of what a Minecraft server tick actually does, reduced to
 * the allocation patterns that matter: per-entity movement plus AABB, per-chunk
 * block-id histograms (the {@code PalettedContainer} access pattern), block
 * entity type counting, and per-tick packet fan-out.
 *
 * <p>Both implementations compute the same answer. Only the second one is
 * allowed to allocate in steady state. Each phase is exposed separately so the
 * benchmark and the live probe can name the allocation they removed instead of
 * reporting one opaque lump.
 */
public final class Workload {

    public record Entity(double x, double y, double z, double vx, double vy, double vz) {}

    /** Baseline: one immutable box per entity per tick, like vanilla. */
    public record Aabb(double minX, double minY, double minZ,
                       double maxX, double maxY, double maxZ) {
        public double checksum() {
            return minX * 0.25 + minY * 0.125 + minZ * 0.0625
                    + maxX * 0.03125 + maxY * 0.015625 + maxZ * 0.0078125;
        }
    }

    public static final int ENTITIES = 4096;
    public static final int CHUNKS = 512;
    public static final int BLOCKS_PER_CHUNK = 4096;
    public static final int VIEWERS = 64;
    public static final int BLOCK_ENTITIES = 512;
    public static final int PALETTE_IDS = 512;
    public static final int PAYLOAD_WORDS = 8;

    private static final double HALF_WIDTH = 0.3;
    private static final double HEIGHT = 1.8;

    private final Entity[] entities;
    private final int[] blockEntityIds;
    private final int[] blockIds;
    private final int[] viewerIds;
    private final int blocksPerChunk;

    private final Vec3Buffer scratchPos;
    private final AabbRef scratchBox = new AabbRef();
    private final IntIntCounter blockEntityCounts;
    private final IntIntCounter sectionCounts;
    private final short[] fanout;
    private OffHeapBlockIds offHeapBlocks;

    public Workload(long seed) {
        this(seed, ENTITIES, CHUNKS, BLOCKS_PER_CHUNK, VIEWERS, BLOCK_ENTITIES);
    }

    public Workload(long seed, int entityCount, int chunkCount, int perChunk,
                    int viewerCount, int blockEntityCount) {
        java.util.Random r = new java.util.Random(seed);
        entities = new Entity[entityCount];
        for (int i = 0; i < entityCount; i++) {
            entities[i] = new Entity(r.nextDouble() * 1000, r.nextDouble() * 384,
                    r.nextDouble() * 1000, r.nextGaussian() * 0.2,
                    r.nextGaussian() * 0.1, r.nextGaussian() * 0.2);
        }
        blockEntityIds = new int[blockEntityCount];
        for (int i = 0; i < blockEntityCount; i++) blockEntityIds[i] = r.nextInt(256);

        blocksPerChunk = perChunk;
        blockIds = new int[chunkCount * perChunk];
        for (int i = 0; i < blockIds.length; i++) blockIds[i] = r.nextInt(PALETTE_IDS);

        viewerIds = new int[viewerCount];
        for (int i = 0; i < viewerCount; i++) viewerIds[i] = 1000 + i;

        scratchPos = new Vec3Buffer(entityCount);
        blockEntityCounts = new IntIntCounter(blockEntityCount);
        sectionCounts = new IntIntCounter(Math.min(PALETTE_IDS, perChunk));
        fanout = new short[viewerCount * PAYLOAD_WORDS * 2];
    }

    /** Moves the block-id table out of the Java heap; only used by the FFM path. */
    public Workload useOffHeapBlockIds() {
        if (offHeapBlocks == null) offHeapBlocks = new OffHeapBlockIds(blockIds);
        return this;
    }

    public boolean offHeapBlockIds() { return offHeapBlocks != null; }

    public long offHeapBytes() { return offHeapBlocks == null ? 0 : offHeapBlocks.offHeapBytes(); }

    public void close() {
        if (offHeapBlocks != null) {
            offHeapBlocks.close();
            offHeapBlocks = null;
        }
    }

    // ---------------------------------------------------------------- phases

    public double baseline() {
        return baselineEntity() + baselineBlockEntity() + baselineChunkGen() + baselineNetwork();
    }

    public double optimized() {
        return optimizedEntity() + optimizedBlockEntity() + optimizedChunkGen() + optimizedNetwork();
    }

    /** Entity tick: position integration plus one immutable AABB per entity. */
    public double baselineEntity() {
        double sum = 0;
        List<Vec3> positions = new ArrayList<>(entities.length);
        List<Aabb> boxes = new ArrayList<>(entities.length);
        for (Entity e : entities) {
            Vec3 p = new Vec3(e.x(), e.y(), e.z());
            Vec3 v = new Vec3(e.vx(), e.vy(), e.vz());
            Vec3 moved = p.add(v).scale(0.98);
            positions.add(moved);
            boxes.add(new Aabb(moved.x() - HALF_WIDTH, moved.y(), moved.z() - HALF_WIDTH,
                    moved.x() + HALF_WIDTH, moved.y() + HEIGHT, moved.z() + HALF_WIDTH));
        }
        for (Vec3 p : positions) sum += p.x() + p.y() * 3 + p.z() * 7;
        for (Aabb b : boxes) sum += b.checksum();
        return sum;
    }

    public double optimizedEntity() {
        double sum = 0;
        scratchPos.clear();
        for (Entity e : entities) {
            scratchPos.add((e.x() + e.vx()) * 0.98, (e.y() + e.vy()) * 0.98,
                    (e.z() + e.vz()) * 0.98);
        }
        for (int i = 0, n = scratchPos.size(); i < n; i++) {
            sum += scratchPos.getX(i) + scratchPos.getY(i) * 3 + scratchPos.getZ(i) * 7;
        }
        for (int i = 0, n = scratchPos.size(); i < n; i++) {
            scratchBox.setFromCentre(scratchPos.getX(i), scratchPos.getY(i), scratchPos.getZ(i),
                    HALF_WIDTH, HEIGHT);
            sum += scratchBox.checksum();
        }
        return sum;
    }

    /** Block entity tick: type histogram, boxed map in the baseline. */
    public double baselineBlockEntity() {
        double sum = 0;
        Map<Integer, Integer> counts = new HashMap<>();
        for (int id : blockEntityIds) counts.merge(id, 1, Integer::sum);
        for (Map.Entry<Integer, Integer> en : counts.entrySet()) {
            sum += en.getKey() * 0.5 + en.getValue();
        }
        return sum;
    }

    public double optimizedBlockEntity() {
        blockEntityCounts.clear();
        for (int id : blockEntityIds) blockEntityCounts.add(id, 1);
        return blockEntityCounts.checksum();
    }

    /** Chunk generation: per-section palette histogram, like PalettedContainer. */
    public double baselineChunkGen() {
        double sum = 0;
        int cursor = 0;
        int chunks = blockIds.length / blocksPerChunk;
        for (int c = 0; c < chunks; c++) {
            Map<Integer, Integer> histogram = new HashMap<>();
            for (int i = 0; i < blocksPerChunk; i++) {
                int id = blockIds[cursor++];
                histogram.merge(id, 1, Integer::sum);
            }
            for (Map.Entry<Integer, Integer> en : histogram.entrySet()) {
                sum += en.getKey() * 0.5 + en.getValue();
            }
        }
        return sum;
    }

    public double optimizedChunkGen() {
        double sum = 0;
        int cursor = 0;
        int chunks = blockIds.length / blocksPerChunk;
        boolean offHeap = offHeapBlocks != null;
        for (int c = 0; c < chunks; c++) {
            sectionCounts.clear();
            for (int i = 0; i < blocksPerChunk; i++) {
                sectionCounts.add(offHeap ? offHeapBlocks.get(cursor++) : blockIds[cursor++], 1);
            }
            sum += sectionCounts.checksum();
        }
        return sum;
    }

    /** Network flush: one payload per viewer per tick. */
    public double baselineNetwork() {
        double sum = 0;
        for (int viewer : viewerIds) {
            List<short[]> payload = new ArrayList<>();
            for (int i = 0; i < PAYLOAD_WORDS; i++) {
                payload.add(new short[]{(short) (viewer + i), (short) i});
            }
            for (short[] p : payload) sum += p[0] + p[1];
        }
        return sum;
    }

    public double optimizedNetwork() {
        // One shared frame buffer, filled once, then verified in place.
        int cursor = 0;
        for (int viewer : viewerIds) {
            for (int i = 0; i < PAYLOAD_WORDS; i++) {
                fanout[cursor++] = (short) (viewer + i);
                fanout[cursor++] = (short) i;
            }
        }
        double sum = 0;
        for (int i = 0; i < cursor; i += 2) sum += fanout[i] + fanout[i + 1];
        return sum;
    }
}