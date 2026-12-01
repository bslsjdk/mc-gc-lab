package dev.gclab.mod;

import dev.gclab.core.Bench;
import dev.gclab.native.NativeKernel;
import net.minecraft.server.MinecraftServer;
import net.neoforged.bus.api.IEventBus;
import net.neoforged.fml.common.Mod;
import net.neoforged.neoforge.common.NeoForge;
import net.neoforged.neoforge.event.server.ServerStartedEvent;
import net.neoforged.neoforge.event.tick.ServerTickEvent;

/**
 * Entry point.
 *
 * <p>An empty server has nothing to tick, so entity and block entity phases read
 * zero calls and the measurement says nothing. With {@code -Dgclab.autotest=true}
 * the mod drives real load through the vanilla command system: force-loads a
 * region, raises the random tick speed and summons persistent mobs. That way the
 * phase split is measured against actual vanilla work, not against an idle
 * server.
 *
 * <p>The load has to be *repeatable*, otherwise the A/B comparison is measuring
 * two different servers. Three things broke that before: zombies summoned at
 * y=80 in a normal world fell onto random terrain and died from fall damage at
 * different times, daylight burned them, and natural spawning added mobs mid-run.
 * So the CI world is superflat, the mobs are summoned standing on the surface,
 * the time is pinned to midnight, fire tick and daylight cycle are off and mob
 * spawning is disabled. Same seed plus same population means the entity tick
 * count of two runs matches, which is the precondition for believing any
 * percentage.
 *
 * <p>Superflat is the right world for measuring allocation and the wrong world for
 * proving correctness: every block there is a full cube, so a shape cache that
 * returned a wrong shape would still land entities in the right block. With
 * {@code -Dgclab.autotest.terrain=true} the load instead builds a field of mixed
 * collision shapes — stairs, slabs, fences, walls, water — and summons the mobs
 * onto it, so their pathing actually exercises the non-cube code paths. That mode
 * exists for the parity job, which compares a full world fingerprint between the
 * baseline and the optimized run and requires it to be identical.
 */
@Mod(GcLab.MOD_ID)
public final class GcLab {
    public static final String MOD_ID = "gclab";

    public GcLab(IEventBus modBus) {
        // Report the compute backend before any tick runs. This is deliberately the
        // first thing the mod does: if the native kernel is missing, the log says so
        // with the exact reason, and -Dgclab.native=require turns that into a crash
        // instead of a silent downgrade to the Java reference.
        NativeKernel.report();
        NeoForge.EVENT_BUS.addListener(GcLab::onServerStarted);
    }

    private static void onServerStarted(ServerStartedEvent event) {
        if (Boolean.getBoolean("gclab.bench")) {
            System.out.println("[gclab] running embedded benchmark");
            try {
                Bench.main(new String[0]);
            } catch (Throwable t) {
                System.err.println("[gclab] benchmark failed: " + t);
                t.printStackTrace();
            }
        }

        MinecraftServer server = event.getServer();
        if (Boolean.getBoolean("gclab.autotest")) {
            server.execute(() -> driveLoad(server));
        }

        TickAllocProbe.install(server);
    }

    /** Issues vanilla commands so the server actually has entities and loaded chunks. */
    private static void driveLoad(MinecraftServer server) {
        int radius = Integer.getInteger("gclab.autotest.radius", 6);
        int entities = Integer.getInteger("gclab.autotest.entities", 200);
        // Superflat surface sits at y=-61, so feet at -60 is a standing spawn:
        // no fall, no lava, no cave, nothing that can quietly remove an entity.
        double ground = Double.parseDouble(System.getProperty("gclab.autotest.ground", "-60"));
        boolean terrain = Boolean.getBoolean("gclab.autotest.terrain");
        // Roam mode: no summoned mobs, real generated terrain, and the loaded
        // area grows while the measurement runs. This is the "walking around a
        // real world" load, which the superflat rig cannot produce at all.
        boolean roam = Boolean.getBoolean("gclab.autotest.roam");
        if (roam) {
            entities = Integer.getInteger("gclab.autotest.entities", 0);
        }

        System.out.println("[gclab] autotest: forceload radius=" + radius + " entities=" + entities
                + " terrain=" + terrain);
        run(server, "forceload add -" + radius * 16 + " -" + radius * 16
                + " " + radius * 16 + " " + radius * 16);
        // Random ticks must stay off in terrain mode: grass spreading and flowers
        // growing would change block states differently between two runs, and the
        // parity job compares collision results between runs. In the allocation
        // measurement they stay on, because they are real work worth measuring.
        run(server, "gamerule randomTickSpeed " + (terrain ? 0 : roam ? 3 : 20));
        run(server, "gamerule doMobSpawning false");
        run(server, "gamerule doDaylightCycle false");
        run(server, "gamerule doFireTick false");
        run(server, "gamerule mobGriefing false");
        run(server, "time set midnight");
        run(server, "weather clear");

        if (terrain) {
            buildObstacleField(server, (int) ground);
        }
        if (roam) {
            startRoam(server);
        }

        for (int i = 0; i < entities; i++) {
            double x = (i % 20) * 2.5 - 25;
            double z = (i / 20) * 2.5 - 25;
            run(server, "summon minecraft:zombie " + x + " " + ground + " " + z
                    + " {PersistenceRequired:1b,NoAI:0b}");
        }
        System.out.println("[gclab] autotest: load issued");

        // The allocation profile is started by TickAllocProbe after a warmup, so
        // it describes the steady state instead of chunk generation and the
        // summon burst.
    }

    /**
     * Lays out one row of each collision shape vanilla actually has, in a ring
     * around the summon area. Mob pathing walks into these and asks for exactly the
     * non-cube {@code VoxelShape}s a full-block world never produces.
     *
     * <p>All commands are absolute and deterministic: same seed, same field, every
     * run.
     */
    private static void buildObstacleField(MinecraftServer server, int ground) {
        int y = ground;
        // A solid base so nothing falls through the world.
        run(server, "fill -34 " + (y - 1) + " -34 34 " + (y - 1) + " 34 minecraft:stone");
        // Rings of single-shape rows at increasing distance, so mobs cross them
        // while pathing rather than standing still on one block.
        String[] shapes = {
            "minecraft:oak_stairs", "minecraft:smooth_stone_slab", "minecraft:oak_fence",
            "minecraft:cobblestone_wall", "minecraft:chest", "minecraft:cauldron",
            "minecraft:hopper", "minecraft:composter"
        };
        for (int r = 0; r < shapes.length; r++) {
            int d = 10 + r * 3;
            String block = shapes[r];
            // Four sides of a square ring, one block tall.
            run(server, "fill -" + d + " " + y + " -" + d + " " + d + " " + y + " -" + d + " " + block);
            run(server, "fill -" + d + " " + y + " " + d + " " + d + " " + y + " " + d + " " + block);
            run(server, "fill -" + d + " " + y + " -" + d + " -" + d + " " + y + " " + d + " " + block);
            run(server, "fill " + d + " " + y + " -" + d + " " + d + " " + y + " " + d + " " + block);
        }
        // A pool: fluid collision is a different shape again.
        run(server, "fill -4 " + y + " 14 4 " + y + " 20 minecraft:water");
        // Scaffolding and a ladder exercise climbable shapes with a non-full box.
        run(server, "fill -16 " + y + " -2 -16 " + (y + 3) + " -2 minecraft:scaffolding");
        System.out.println("[gclab] autotest: obstacle field built at y=" + y);
    }

    /**
     * Grows the force-loaded area while the measurement runs, so terrain is
     * generated continuously instead of once during warmup.
     *
     * <p>This is the load a player produces by walking: chunks appear ahead of
     * them, get lit, get populated, and the collision caches see whatever the
     * generator built. A superflat world cannot produce any of that, and neither
     * can a force-load that finishes before the measured window opens.
     *
     * <p>Deterministic on purpose: the ring schedule is driven by a tick counter,
     * not by wall time, so the baseline and optimized runs generate the same
     * rings at the same ticks.
     */
    private static void startRoam(MinecraftServer server) {
        int startRadius = Integer.getInteger("gclab.roam.start", 6);
        int endRadius = Integer.getInteger("gclab.roam.end", 16);
        int stepTicks = Integer.getInteger("gclab.roam.step", 150);
        System.out.println("[gclab] roam: rings " + startRadius + ".." + endRadius
                + " every " + stepTicks + " ticks, real terrain");
        int[] state = {0, startRadius};
        NeoForge.EVENT_BUS.addListener(ServerTickEvent.Post.class, e -> {
            state[0]++;
            if (state[0] % stepTicks != 0) return;
            int r = ++state[1];
            if (r > endRadius) return;
            int c = r * 16;
            run(server, "forceload add " + (-c) + " " + (-c) + " " + c + " " + c);
            System.out.println("[gclab] roam: ring " + r + " forceloaded, "
                    + (2 * r + 1) + "x" + (2 * r + 1) + " chunks requested");
        });
    }

    private static void run(MinecraftServer server, String command) {
        try {
            server.getCommands().performPrefixedCommand(server.createCommandSourceStack(), command);
        } catch (Throwable t) {
            System.err.println("[gclab] autotest command failed: " + command + " -> " + t);
        }
    }
}