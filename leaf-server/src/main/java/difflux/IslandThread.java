package difflux;

import ca.spottedleaf.moonrise.common.util.TickThread;
import java.util.Map;
import java.util.WeakHashMap;
import net.minecraft.util.RandomSource;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.redstone.CollectingNeighborUpdater;

/**
 * A worker that ticks islands. It is a {@link TickThread}, so Paper's and Moonrise's tick-thread checks accept it
 * (and {@code Bukkit.isPrimaryThread()} is true inside island code, as on the tick thread).
 *
 * <p>Per-thread state replaces level-wide scratch state that vanilla and Paper keep in single fields: the level
 * random, the neighbour-update queue, the block-entity and hopper flags, the wire signal flag and a few more.
 */
public final class IslandThread extends TickThread {
    /** Island being ticked, or null between islands. */
    volatile Islands.Island island;
    /** Doing island work (counted in Islands.running); false while parked, waiting or idle. */
    volatile boolean working;
    /** Depth of plugin code running under the shared plugin lock (PluginSafety.runPluginCode). */
    int pluginDepth;
    /** Depth of plugin code holding the shared plugin lock; set when plugin code paused the world (ends with it). */
    int lockedDepth;
    boolean escalatedInPlugin;
    /** Ran on while another thread held the pause: parks again at its next block or entity access (Islands.repark). */
    volatile boolean escaped;

    final RandomSource random = new ca.spottedleaf.moonrise.common.util.ThreadUnsafeRandom(
            net.minecraft.world.level.levelgen.RandomSupport.generateUniqueSeed());

    public final ca.spottedleaf.moonrise.common.util.SimpleThreadUnsafeRandom simpleRandom = new ca.spottedleaf.moonrise.common.util.SimpleThreadUnsafeRandom(
            net.minecraft.world.level.levelgen.RandomSupport.generateUniqueSeed());

    /** Weak keys: an unloaded world must not stay reachable from the island threads (Level keeps identity equals). */
    private final Map<Level, CollectingNeighborUpdater> updaters = new WeakHashMap<>();

    /** Thread-local {@code CraftEventFactory.sourceBlockOverride}. */
    public net.minecraft.core.BlockPos sourceBlockOverride;

    /** Thread-local copies of {@code BlockEntity.ignoreBlockEntityUpdates} and the hopper push-event flag. */
    public boolean ignoreBlockEntityUpdates;
    public boolean skipPushModeEventFire;
    public boolean skipPullModeEventFire;
    public boolean updatingNavigations;
    /** Diffract: per-attempt random used by the spawn dry pass and its replay (null = normal random). */
    RandomSource randomOverride;
    final ca.spottedleaf.moonrise.common.util.ThreadUnsafeRandom spawnRandom = new ca.spottedleaf.moonrise.common.util.ThreadUnsafeRandom(0L);
    // Diffract start - Leaf keeps these scratch objects once per level; island threads need their own
    private final org.dreeam.leaf.world.EntityPushState pushState = new org.dreeam.leaf.world.EntityPushState();
    private final org.dreeam.leaf.world.EntityCollisionCache collisionCache = new org.dreeam.leaf.world.EntityCollisionCache();
    private final org.dreeam.leaf.util.FastBitRadixSort radixSort = new org.dreeam.leaf.util.FastBitRadixSort();

    private final it.unimi.dsi.fastutil.longs.LongSet slopeVisited = new it.unimi.dsi.fastutil.longs.LongOpenHashSet(512);
    private final net.minecraft.world.level.material.FlowingFluid.SlopeDistanceNodeDeque slopeQueue = new net.minecraft.world.level.material.FlowingFluid.SlopeDistanceNodeDeque();

    public static it.unimi.dsi.fastutil.longs.LongSet slopeVisited(final it.unimi.dsi.fastutil.longs.LongSet levelSet) {
        return Thread.currentThread() instanceof IslandThread t ? t.slopeVisited : levelSet;
    }

    public static net.minecraft.world.level.material.FlowingFluid.SlopeDistanceNodeDeque slopeQueue(final net.minecraft.world.level.material.FlowingFluid.SlopeDistanceNodeDeque levelQueue) {
        return Thread.currentThread() instanceof IslandThread t ? t.slopeQueue : levelQueue;
    }

    private final net.minecraft.core.BlockPos.MutableBlockPos randomTickPos = new net.minecraft.core.BlockPos.MutableBlockPos();

    public static net.minecraft.core.BlockPos.MutableBlockPos randomTickPos(final net.minecraft.core.BlockPos.MutableBlockPos levelPos) {
        return Thread.currentThread() instanceof IslandThread t ? t.randomTickPos : levelPos;
    }

    public static org.dreeam.leaf.world.EntityPushState pushState(final org.dreeam.leaf.world.EntityPushState levelState) {
        return Thread.currentThread() instanceof IslandThread t ? t.pushState : levelState;
    }

    public static org.dreeam.leaf.world.EntityCollisionCache collisionCache(final org.dreeam.leaf.world.EntityCollisionCache levelCache) {
        return Thread.currentThread() instanceof IslandThread t ? t.collisionCache : levelCache;
    }

    public static org.dreeam.leaf.util.FastBitRadixSort radixSort(final org.dreeam.leaf.util.FastBitRadixSort levelSort) {
        return Thread.currentThread() instanceof IslandThread t ? t.radixSort : levelSort;
    }
    // Diffract end

    /** Thread-local inverse of {@code RedStoneWireBlock.shouldSignal}. */
    public boolean wireNoSignal;
    /** Diffract: thread-local copy of {@code Level.shouldConsumeArrow}. */
    public boolean shouldConsumeArrow = true;

    /** Thread-local copy of {@code Level.randValue} (getBlockRandomPos). */
    public int randValue = java.util.concurrent.ThreadLocalRandom.current().nextInt();

    /** Checkerboard sub-area of the item being ticked (see {@link Reach}); subShift -1 = none. */
    long subKey;
    int subShift = -1;

    IslandThread(final Runnable body, final String name) {
        super(body, name);
        this.setDaemon(true);
    }

    public CollectingNeighborUpdater neighborUpdater(final Level level, final int maxChainedNeighborUpdates) {
        CollectingNeighborUpdater u = this.updaters.get(level);
        if (u == null) {
            u = new CollectingNeighborUpdater(level, maxChainedNeighborUpdates);
            this.updaters.put(level, u);
        }
        return u;
    }

    /** Back to defaults after a unit of island work, also after an exception (see Islands.resetThreadState). */
    void resetState() {
        this.randomOverride = null;
        this.sourceBlockOverride = null;
        this.ignoreBlockEntityUpdates = false;
        this.skipPushModeEventFire = false;
        this.skipPullModeEventFire = false;
        this.updatingNavigations = false;
        this.wireNoSignal = false;
        this.subShift = -1;
    }

    public static IslandThread currentOrNull() {
        return Thread.currentThread() instanceof IslandThread t ? t : null;
    }
}
