package difflux;

import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.LongAdder;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.util.Mth;
import net.minecraft.world.level.Level;
import net.minecraft.world.phys.AABB;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * How far island code may reach, and the checks that keep it there.
 *
 * <p>Island phase: islands are at least one cell (8 chunks) apart, and each island reads and writes at most
 * {@value #ISLAND_CHUNKS} chunks (64 blocks) beyond its own cells, so two islands never touch the same chunk.
 *
 * <p>Checkerboard sub-phase: sub-areas of one colour are one sub-area apart (4 chunks for entities and block
 * entities, 2 for chunk ticks). Each reads at most 3 (entities, block entities) or 1 (chunk ticks) chunks beyond its
 * sub-area and writes at most 1 chunk beyond it.
 *
 * <p>Code that would reach further (a long entity search or path, a big explosion, a far move, a long piston chain)
 * runs with every other island stopped. {@code -Ddifflux.checkReach=true} logs every block, entity or tick access
 * that leaves these limits without a stop (for testing; slow).
 */
public final class Reach {
    private Reach() {
    }

    static final int ISLAND_CHUNKS = 4;
    /** Moves up to this many blocks stay inside every write limit. */
    static final double SHORT_MOVE = 12.0;
    /** Boxes wider than this (in chunks) always stop the world instead of being checked cell by cell. */
    private static final int MAX_CHECKED_CHUNKS = 256;

    public static final boolean CHECK = Boolean.getBoolean("difflux.checkReach");
    private static final Logger LOGGER = LoggerFactory.getLogger("Difflux");
    static final ConcurrentHashMap<String, LongAdder> VIOLATIONS = new ConcurrentHashMap<>();

    private static long key(final int x, final int z) {
        return ((long) x << 32) | (z & 0xFFFFFFFFL);
    }

    /**
     * True when the calling code may touch chunks [minCX..maxCX] x [minCZ..maxCZ] of {@code level} without stopping
     * the world: outside a parallel phase, off island threads, while holding a stop, or inside this thread's limits.
     */
    public static boolean ok(final Level level, final int minCX, final int minCZ, final int maxCX, final int maxCZ, final boolean write) {
        if (!Islands.PARALLEL) {
            return true;
        }
        final Thread t = Thread.currentThread();
        if (Islands.stopOwner == t) {
            return true;
        }
        final Islands.Island is = Islands.current();
        if (is == null) {
            return true; // not island code: async threads keep Paper's rules
        }
        if (is.level != level) {
            return false;
        }
        if (maxCX - minCX > MAX_CHECKED_CHUNKS || maxCZ - minCZ > MAX_CHECKED_CHUNKS) {
            return false;
        }
        if (is.checker && subShift(t) >= 0) {
            final long sub;
            final int shift;
            if (t instanceof IslandThread it) {
                sub = it.subKey;
                shift = it.subShift;
            } else {
                sub = Islands.mainSubKey;
                shift = Islands.mainSubShift;
            }
            final int sx = (int) (sub >> 32), sz = (int) sub;
            final int r = write ? 1 : (shift >= 2 ? 3 : 1);
            return minCX >= (sx << shift) - r && maxCX <= ((sx + 1) << shift) - 1 + r
                    && minCZ >= (sz << shift) - r && maxCZ <= ((sz + 1) << shift) - 1 + r;
        }
        final ServerLevel sl = is.level;
        final int s = Islands.CELL_SHIFT;
        final int c0x = (minCX - ISLAND_CHUNKS) >> s, c1x = (maxCX + ISLAND_CHUNKS) >> s;
        final int c0z = (minCZ - ISLAND_CHUNKS) >> s, c1z = (maxCZ + ISLAND_CHUNKS) >> s;
        // usual case: the range lies in the 3x3 cells around an own cell; active neighbours of a cell are always in its island
        final int ccx = ((minCX + maxCX) >> 1) >> s, ccz = ((minCZ + maxCZ) >> 1) >> s;
        if (c0x >= ccx - 1 && c1x <= ccx + 1 && c0z >= ccz - 1 && c1z <= ccz + 1) {
            final Islands.Cell c = sl.diffluxCells.get(key(ccx, ccz));
            if (c != null && c.stamp == sl.diffluxStamp && c.island == is) {
                return true;
            }
        }
        for (int x = c0x; x <= c1x; ++x) {
            for (int z = c0z; z <= c1z; ++z) {
                final Islands.Cell c = sl.diffluxCells.get(key(x, z));
                if (c != null && c.stamp == sl.diffluxStamp && c.island != null && c.island != is) {
                    return false;
                }
            }
        }
        return true;
    }

    /** Sub-area size of this thread's checkerboard item, or -1 between items (then the island's own rule applies). */
    private static int subShift(final Thread t) {
        return t instanceof IslandThread it ? it.subShift : Islands.mainSubShift;
    }

    /** {@link #ok} for a block-coordinate box, plus a margin in blocks. */
    public static boolean okBlocks(final Level level, final double minX, final double minZ, final double maxX, final double maxZ,
                                   final double margin, final boolean write) {
        if (!Islands.PARALLEL) {
            return true;
        }
        return ok(level, Mth.floor(minX - margin) >> 4, Mth.floor(minZ - margin) >> 4,
                Mth.floor(maxX + margin) >> 4, Mth.floor(maxZ + margin) >> 4, write);
    }

    /** True when island code must stop the world before touching this chunk range. */
    public static boolean mustStop(final Level level, final int minCX, final int minCZ, final int maxCX, final int maxCZ, final boolean write) {
        return Islands.PARALLEL && !ok(level, minCX, minCZ, maxCX, maxCZ, write) && Islands.mustStop();
    }

    /** True when island code must stop the world before touching this block box (grown by {@code margin} blocks). */
    public static boolean mustStop(final Level level, final AABB box, final double margin, final boolean write) {
        return Islands.PARALLEL && !okBlocks(level, box.minX, box.minZ, box.maxX, box.maxZ, margin, write) && Islands.mustStop();
    }

    /** True when island code must stop the world before touching blocks within {@code radius} of (x, z). */
    public static boolean mustStop(final Level level, final double x, final double z, final double radius, final boolean write) {
        return Islands.PARALLEL && !okBlocks(level, x, z, x, z, radius, write) && Islands.mustStop();
    }

    /** True when island code must stop the world before reading the blocks between two points (line of sight, ray casts). */
    public static boolean mustStopRay(final Level level, final net.minecraft.world.phys.Vec3 from, final net.minecraft.world.phys.Vec3 to) {
        return Islands.PARALLEL
                && !okBlocks(level, Math.min(from.x, to.x), Math.min(from.z, to.z), Math.max(from.x, to.x), Math.max(from.z, to.z), 1.0, false)
                && Islands.mustStop();
    }

    /** True when island code must stop the world before moving something from (fromX, fromZ) to (toX, toZ). */
    public static boolean mustStopMove(final Level level, final double fromX, final double fromZ, final double toX, final double toZ) {
        if (!Islands.PARALLEL) {
            return false;
        }
        if (Math.abs(toX - fromX) <= SHORT_MOVE && Math.abs(toZ - fromZ) <= SHORT_MOVE) {
            return false;
        }
        final int cx = Mth.floor(toX) >> 4, cz = Mth.floor(toZ) >> 4;
        return !ok(level, cx, cz, cx, cz, true) && Islands.mustStop();
    }

    /**
     * A block or entity write past this thread's limit. Long-reaching code is guarded where it starts (searches, paths,
     * explosions, moves); if something still gets here the write itself runs with the world stopped, and the place is
     * logged once, because the code that led to it may also have read past the limit.
     */
    public static boolean mustStopWrite(final Level level, final int chunkX, final int chunkZ) {
        if (!Islands.PARALLEL || ok(level, chunkX, chunkZ, chunkX, chunkZ, true) || !Islands.mustStop()) {
            return false;
        }
        report(chunkX, chunkZ, "write-paused", "write past the island's limit, ran with the world paused (please report)");
        return true;
    }

    // ---------------------------------------------------------------- -Ddifflux.checkReach

    public static void read(final Level level, final int blockX, final int blockZ) {
        if (CHECK) {
            check(level, blockX >> 4, blockZ >> 4, false, "read");
        }
    }

    public static void write(final Level level, final int blockX, final int blockZ) {
        if (CHECK) {
            check(level, blockX >> 4, blockZ >> 4, true, "write");
        }
    }

    public static void readChunk(final Level level, final int chunkX, final int chunkZ) {
        if (CHECK) {
            check(level, chunkX, chunkZ, false, "read");
        }
    }

    public static void writeChunk(final Level level, final int chunkX, final int chunkZ) {
        if (CHECK) {
            check(level, chunkX, chunkZ, true, "write");
        }
    }

    public static void entity(final Level level, final double x, final double z) {
        if (CHECK) {
            check(level, Mth.floor(x) >> 4, Mth.floor(z) >> 4, true, "entity");
        }
    }

    private static void check(final Level level, final int cx, final int cz, final boolean write, final String what) {
        if (!Islands.PARALLEL || !(level instanceof ServerLevel) || Islands.current() == null || ok(level, cx, cz, cx, cz, write)) {
            return;
        }
        report(cx, cz, what, "reach " + what);
    }

    private static void report(final int cx, final int cz, final String what, final String message) {
        final String site = StackWalker.getInstance().walk(st -> st.skip(2)
                .filter(f -> !f.getClassName().startsWith("difflux.Reach"))
                .limit(8)
                .map(f -> f.getClassName().substring(f.getClassName().lastIndexOf('.') + 1) + "." + f.getMethodName() + ":" + f.getLineNumber())
                .reduce((a, b) -> a + " < " + b).orElse("?"));
        final String k = what + " " + site;
        final LongAdder fresh = new LongAdder();
        final LongAdder n = VIOLATIONS.putIfAbsent(k, fresh);
        if (n == null) {
            final Islands.Island is = Islands.current();
            LOGGER.warn("{} at chunk {},{} ({}) from {}", message, cx, cz,
                    is != null && is.checker && subShift(Thread.currentThread()) >= 0 ? "checkerboard" : "island", site);
            fresh.increment();
        } else {
            n.increment();
        }
    }

    private static final java.lang.management.ThreadMXBean THREADS = java.lang.management.ManagementFactory.getThreadMXBean();

    /**
     * -Ddifflux.checkReach: a stop requested while holding a monitor deadlocks if another island blocks on that monitor
     * (it never reaches a safepoint). Logs each such site once.
     */
    static void checkNoMonitorsHeld() {
        final java.lang.management.ThreadInfo[] info = THREADS.getThreadInfo(new long[]{Thread.currentThread().threadId()}, true, false);
        if (info.length == 0 || info[0] == null || info[0].getLockedMonitors().length == 0) {
            return;
        }
        final StringBuilder held = new StringBuilder();
        for (final java.lang.management.MonitorInfo m : info[0].getLockedMonitors()) {
            held.append(m.getClassName()).append(' ');
        }
        final String site = StackWalker.getInstance().walk(st -> st.skip(2).limit(6)
                .map(f -> f.getClassName().substring(f.getClassName().lastIndexOf('.') + 1) + "." + f.getMethodName() + ":" + f.getLineNumber())
                .reduce((a, b) -> a + " < " + b).orElse("?"));
        if (VIOLATIONS.putIfAbsent("stw-under-lock " + site, new LongAdder()) == null) {
            LOGGER.warn("stop requested while holding monitors [{}] from {}", held.toString().trim(), site);
        }
    }

    public static String summary() {
        long total = 0;
        for (final LongAdder a : VIOLATIONS.values()) {
            total += a.sum();
        }
        return "reachViolations=" + total + " sites=" + VIOLATIONS.size();
    }
}
