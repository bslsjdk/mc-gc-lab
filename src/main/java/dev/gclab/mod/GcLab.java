package dev.gclab.mod;

import dev.gclab.core.Bench;
import net.minecraft.server.MinecraftServer;
import net.neoforged.bus.api.IEventBus;
import net.neoforged.fml.common.Mod;
import net.neoforged.neoforge.common.NeoForge;
import net.neoforged.neoforge.event.server.ServerStartedEvent;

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
 */
@Mod(GcLab.MOD_ID)
public final class GcLab {
    public static final String MOD_ID = "gclab";

    public GcLab(IEventBus modBus) {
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

        System.out.println("[gclab] autotest: forceload radius=" + radius + " entities=" + entities);
        run(server, "forceload add -" + radius * 16 + " -" + radius * 16
                + " " + radius * 16 + " " + radius * 16);
        run(server, "gamerule randomTickSpeed 20");
        run(server, "gamerule doMobSpawning false");
        run(server, "gamerule doDaylightCycle false");
        run(server, "gamerule doFireTick false");
        run(server, "gamerule mobGriefing false");
        run(server, "time set midnight");
        run(server, "weather clear");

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

    private static void run(MinecraftServer server, String command) {
        try {
            server.getCommands().performPrefixedCommand(server.createCommandSourceStack(), command);
        } catch (Throwable t) {
            System.err.println("[gclab] autotest command failed: " + command + " -> " + t);
        }
    }
}