package dev.gclab.mod;

import dev.gclab.core.Bench;
import net.neoforged.bus.api.IEventBus;
import net.neoforged.fml.common.Mod;
import net.neoforged.neoforge.common.NeoForge;
import net.neoforged.neoforge.event.server.ServerStartedEvent;

/**
 * Entry point. The mod does two things: it installs a per-tick allocation probe
 * so a real server reports how many bytes each tick hands to the GC, and it can
 * run the standalone benchmark when -Dgclab.bench=true is passed.
 */
@Mod(GcLab.MOD_ID)
public final class GcLab {
    public static final String MOD_ID = "gclab";

    public GcLab(IEventBus modBus) {
        NeoForge.EVENT_BUS.addListener(GcLab::onServerStarted);
    }

    private static void onServerStarted(ServerStartedEvent event) {
        // Run the standalone benchmark before the probe so its garbage does not
        // land in the first measured tick window.
        if (Boolean.getBoolean("gclab.bench")) {
            System.out.println("[gclab] running embedded benchmark");
            try {
                Bench.main(new String[0]);
            } catch (Throwable t) {
                System.err.println("[gclab] benchmark failed: " + t);
                t.printStackTrace();
            }
        }
        TickAllocProbe.install();
    }
}
