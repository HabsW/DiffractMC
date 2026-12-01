package diffract;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Locale;

/**
 * Diffract edition: one code base, two sets of defaults.
 *
 * <ul>
 * <li>{@code low}: old machines with 2-4 cores. One tick thread; Leaf's async pathfinding, async entity tracker and
 * async mob spawning use the spare core.</li>
 * <li>{@code high}: 5 or more hardware threads. Far-apart areas and crowds tick on several cores (island threading); the
 * async helpers that assume a single tick thread are off.</li>
 * </ul>
 *
 * <p>Set in {@code diffract.yml} ({@code edition: auto|low|high}, created on first start) or with
 * {@code -Ddiffract.edition=...}. {@code auto} picks low on 4 or fewer hardware threads.
 */
public final class Edition {
    public static final boolean HIGH;
    public static final String NAME;
    /** High edition with at least one island thread: otherwise Leaf's one-tick-thread helpers keep their low defaults. */
    public static final boolean ISLANDS;

    static {
        String edition = "auto";
        final Path file = Path.of("diffract.yml");
        try {
            if (!Files.exists(file)) {
                Files.writeString(file, """
                        # Diffract edition: auto, low or high.
                        #   low   old machines, 2-4 cores: one tick thread, async helpers on the spare core
                        #   high  5+ threads: far-apart areas and crowds tick on several cores
                        #   auto  low on 4 or fewer hardware threads, otherwise high
                        edition: auto
                        """, StandardCharsets.UTF_8);
            }
            for (String line : Files.readAllLines(file, StandardCharsets.UTF_8)) {
                final int hash = line.indexOf('#');
                if (hash >= 0) line = line.substring(0, hash);
                line = line.trim();
                if (line.startsWith("edition:")) edition = line.substring("edition:".length()).trim().replace("\"", "").replace("'", "");
            }
        } catch (final IOException | RuntimeException e) {
            System.err.println("[Diffract] could not read diffract.yml: " + e);
        }
        edition = System.getProperty("diffract.edition", edition).trim().toLowerCase(Locale.ROOT);
        final int threads = Runtime.getRuntime().availableProcessors();
        HIGH = switch (edition) {
            case "high" -> true;
            case "low" -> false;
            case "auto" -> threads > 4;
            default -> {
                System.err.println("[Diffract] unknown edition '" + edition + "' in diffract.yml or -Ddiffract.edition, using auto");
                yield threads > 4;
            }
        };
        ISLANDS = HIGH && Boolean.parseBoolean(System.getProperty("difflux.islands", "true"))
                && Integer.getInteger("difflux.islandThreads", difflux.Cpu.defaultIslandThreads()) > 0;
        NAME = HIGH ? "high" : "low";
        System.out.println("[Diffract] " + DiffractVersion.VERSION + ", edition " + NAME + " (" + edition + ", " + threads + " hardware threads)");
    }

    private Edition() {
    }

    /** Leaf systems that keep world-wide state for one tick thread are off while island threads run. */
    public static void applyIslandLimits() {
        if (!difflux.Islands.ENABLED || difflux.Islands.THREADS <= 0) {
            return;
        }
        final StringBuilder off = new StringBuilder();
        if (org.dreeam.leaf.config.modules.async.SparklyPaperParallelWorldTicking.enabled) { org.dreeam.leaf.config.modules.async.SparklyPaperParallelWorldTicking.enabled = false; off.append(" parallel-world-ticking"); }
        if (org.dreeam.leaf.config.modules.opt.SleepingBlockEntity.enabled) { org.dreeam.leaf.config.modules.opt.SleepingBlockEntity.enabled = false; off.append(" sleeping-block-entity"); }
        if (org.dreeam.leaf.config.modules.opt.OptimizeMobSpawning.enabled) { org.dreeam.leaf.config.modules.opt.OptimizeMobSpawning.enabled = false; off.append(" optimize-mob-spawning"); }
        if (org.dreeam.leaf.config.modules.opt.OptimizeRandomTick.enabled) { org.dreeam.leaf.config.modules.opt.OptimizeRandomTick.enabled = false; off.append(" optimize-random-tick"); }
        if (org.dreeam.leaf.config.modules.opt.OptimizeDespawn.enabled) { org.dreeam.leaf.config.modules.opt.OptimizeDespawn.enabled = false; off.append(" optimize-mob-despawn"); }
        if (org.dreeam.leaf.config.modules.opt.OptimizeEntityActivation.enabled) { org.dreeam.leaf.config.modules.opt.OptimizeEntityActivation.enabled = false; off.append(" optimize-entity-activation"); }
        if (org.dreeam.leaf.config.modules.opt.MutableBlockPos.enabled) { org.dreeam.leaf.config.modules.opt.MutableBlockPos.enabled = false; off.append(" reuse-random-ticking-blockpos"); }
        if (org.dreeam.leaf.config.modules.async.AsyncMobSpawning.enabled) { org.dreeam.leaf.config.modules.async.AsyncMobSpawning.enabled = false; off.append(" async-mob-spawning"); }
        if (org.dreeam.leaf.config.modules.opt.OptimizeBiome.enabled || org.dreeam.leaf.config.modules.opt.OptimizeBiome.mobSpawn || org.dreeam.leaf.config.modules.opt.OptimizeBiome.advancement) { org.dreeam.leaf.config.modules.opt.OptimizeBiome.enabled = false; org.dreeam.leaf.config.modules.opt.OptimizeBiome.mobSpawn = false; org.dreeam.leaf.config.modules.opt.OptimizeBiome.advancement = false; off.append(" cache-biome"); }
        if (off.length() > 0) {
            System.out.println("[Diffract] off while island threads run:" + off);
        }
    }
}
