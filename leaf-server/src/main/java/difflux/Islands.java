package difflux;

import it.unimi.dsi.fastutil.objects.ObjectLinkedOpenHashSet;
import it.unimi.dsi.fastutil.objects.ObjectOpenCustomHashSet;
import it.unimi.dsi.fastutil.objects.ReferenceOpenHashSet;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Semaphore;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Supplier;
import net.minecraft.core.BlockPos;
import net.minecraft.server.level.ServerChunkCache;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.TickRateManager;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.Mob;
import net.minecraft.world.level.BlockEventData;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.entity.TickingBlockEntity;
import net.minecraft.world.level.chunk.LevelChunk;
import net.minecraft.world.level.material.Fluid;
import net.minecraft.world.ticks.LevelTicks;
import net.minecraft.world.ticks.ScheduledTick;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Island ticking: the parallel core of Difflux.
 *
 * <p>Each tick, everything a level ticks per position is grouped by cell (2^{@link #CELL_SHIFT} chunks square):
 * scheduled block and fluid ticks, natural spawning, random ticks, block events, entities and block entities.
 * Cells that touch, diagonals included, form one island, so two islands are always at least one whole cell
 * (128 blocks by default) apart. Islands tick in parallel, one thread each; inside an island the work runs in
 * vanilla's phase order (block ticks, fluid ticks, spawning, random ticks, block events, entities, block
 * entities) and in vanilla's order within each phase.
 *
 * <p>Nothing that one tick of these does reaches 128 blocks, except teleports, portals, commands and chunk loads;
 * those, and every plugin event that has listeners, run while every other island is stopped at a safepoint
 * ({@link #stopTheWorld}), so they see a quiescent world, as on Paper.
 *
 * <p>World-wide bookkeeping that entity add/remove triggers (tick list, tracker, navigation set, scoreboard,
 * add/remove events) is deferred to the end of the phase and replayed on the tick thread in island order.
 */
public final class Islands {
    private Islands() {
    }

    private static final Logger LOGGER = LoggerFactory.getLogger("Difflux");

    public static final boolean ENABLED = !diffluence.DiffluenceConfig.DISABLE_ALL
            && Boolean.parseBoolean(System.getProperty("difflux.islands", String.valueOf(diffract.Edition.HIGH))); // Diffract - high edition
    /** Island worker threads in addition to the tick thread. */
    public static final int THREADS = Math.max(0, Integer.getInteger("difflux.islandThreads",
            Math.min(15, Runtime.getRuntime().availableProcessors() / 2 - 1)));
    /** Cell edge = 2^CELL_SHIFT chunks. */
    static final int CELL_SHIFT = Integer.getInteger("difflux.islandCellShift", 3);
    /** After a tick with fewer than two islands, use the serial Paper path for this many ticks. */
    static final int RECHECK_TICKS = 20;

    /** True while a parallel phase runs. */
    public static volatile boolean PARALLEL;
    private static Thread mainThread;
    private static volatile Island mainIsland;

    // metrics (tick thread)
    private static int lastJointIslands;
    public static long parallelPhases, serialPhases, islandSum, maxIslands, stwCount, stwNanos, deferred, partitionNanos, phaseNanos;

    /** A cell of the island grid; persistent per level. */
    public static final class Cell {
        final long key;
        final int x, z;
        int stamp = -1;
        int index;
        int parent;
        Island island;
        ServerLevel level;

        Cell(final long key) {
            this.key = key;
            this.x = (int) (key >> 32);
            this.z = (int) key;
        }
    }

    public static final class Island {
        final ServerLevel level;
        final ArrayList<ScheduledTick<Block>> blockTicks = new ArrayList<>();
        final ArrayList<ScheduledTick<Fluid>> fluidTicks = new ArrayList<>();
        final ObjectOpenCustomHashSet<ScheduledTick<?>> blockTickSet = new ObjectOpenCustomHashSet<>(ScheduledTick.UNIQUE_TICK_HASH);
        final ObjectOpenCustomHashSet<ScheduledTick<?>> fluidTickSet = new ObjectOpenCustomHashSet<>(ScheduledTick.UNIQUE_TICK_HASH);
        final ArrayList<LevelChunk> spawnChunks = new ArrayList<>();
        final ArrayList<LevelChunk> randomChunks = new ArrayList<>();
        public final ObjectLinkedOpenHashSet<BlockEventData> blockEvents = new ObjectLinkedOpenHashSet<>();
        final ArrayList<BlockEventData> rescheduleEvents = new ArrayList<>();
        final ArrayList<Entity> entities = new ArrayList<>();
        final ArrayList<TickingBlockEntity> tickers = new ArrayList<>();
        final List<TickingBlockEntity> removedTickers = java.util.Collections.synchronizedList(new ArrayList<>()); // checkerboard helpers add concurrently
        public final ArrayList<Mob> mobs = new ArrayList<>();
        final ArrayList<Runnable> deferred = new ArrayList<>();
        int work;
        Throwable failure;
        Ctx ctx;
        /** Only islands on the critical path split into a checkerboard (others keep their thread busy anyway). */
        boolean checkerAllowed;
        /** True while a checkerboard sub-phase runs: island-local lists are then shared by helper threads. */
        public volatile boolean checker;
        private final ArrayList<net.minecraft.world.entity.ai.navigation.PathNavigation> pendingNavigation = new ArrayList<>();

        Island(final ServerLevel level) {
            this.level = level;
        }

        /** During a checkerboard sub-phase, path recomputes for this island's mobs wait until the colour is done. */
        public boolean deferNavigation(final net.minecraft.world.entity.ai.navigation.PathNavigation navigation) {
            if (!this.checker) {
                return false;
            }
            synchronized (this.pendingNavigation) {
                this.pendingNavigation.add(navigation);
            }
            return true;
        }

        void runPendingNavigation() {
            final ArrayList<net.minecraft.world.entity.ai.navigation.PathNavigation> nav;
            synchronized (this.pendingNavigation) {
                if (this.pendingNavigation.isEmpty()) {
                    return;
                }
                nav = new ArrayList<>(this.pendingNavigation);
                this.pendingNavigation.clear();
            }
            for (final var n : new java.util.LinkedHashSet<>(nav)) {
                n.recomputePath();
            }
        }

        public void addBlockEvent(final BlockEventData e) {
            if (this.checker) {
                synchronized (this.blockEvents) {
                    this.blockEvents.add(e);
                }
            } else {
                this.blockEvents.add(e);
            }
        }

        /** {@code LevelTicks.willTickThisTick} inside the island: collected and not yet run. */
        public boolean willTick(final LevelTicks<?> ticks, final ScheduledTick<?> probe) {
            return (ticks == this.level.diffluxBlockTicks() ? this.blockTickSet : this.fluidTickSet).contains(probe);
        }
    }

    /** The island the current thread is ticking, or null outside a parallel phase. */
    public static Island current() {
        if (!PARALLEL) {
            return null;
        }
        final Thread t = Thread.currentThread();
        if (t instanceof IslandThread it) {
            return it.island;
        }
        return t == mainThread ? mainIsland : null;
    }

    /**
     * Region ownership for plugins ({@code Bukkit.isOwnedByCurrentRegion}): outside a parallel phase the tick
     * thread owns everything; inside one, an island thread owns the chunks of its island's cells (nothing inside a
     * checkerboard sub-phase), and the thread holding a stop-the-world owns everything.
     */
    public static boolean owns(final ServerLevel level, final int chunkX, final int chunkZ) {
        if (!PARALLEL) {
            return ca.spottedleaf.moonrise.common.util.TickThread.isTickThread();
        }
        if (stopOwner == Thread.currentThread()) {
            return true;
        }
        final Island is = current();
        if (is == null || is.checker || is.level != level) {
            return false;
        }
        final Cell c = level.diffluxCells.get(((long) (chunkX >> CELL_SHIFT) << 32) | ((chunkZ >> CELL_SHIFT) & 0xFFFFFFFFL));
        return c != null && c.stamp == level.diffluxStamp && c.island == is;
    }

    public static boolean owns(final ServerLevel level, final int minChunkX, final int minChunkZ, final int maxChunkX, final int maxChunkZ) {
        for (int x = minChunkX; x <= maxChunkX; ++x) {
            for (int z = minChunkZ; z <= maxChunkZ; ++z) {
                if (!owns(level, x, z)) {
                    return false;
                }
            }
        }
        return true;
    }

    public static boolean inParallelPhase() {
        return PARALLEL;
    }

    /** True while the calling thread holds the world stop (every other island is parked; ordered by LOCK). */
    public static boolean holdsStop() {
        return stopOwner == Thread.currentThread();
    }

    /** True when the caller is island code that must stop the world before a world-wide action. */
    public static boolean mustStop() {
        return PARALLEL && current() != null && stopOwner != Thread.currentThread();
    }

    /** Defers {@code r} to the end of the parallel phase if called from island code; returns false otherwise. */
    public static boolean defer(final Runnable r) {
        final Island is = current();
        if (is == null) {
            return false;
        }
        if (is.checker) {
            synchronized (is.deferred) {
                is.deferred.add(r);
            }
        } else {
            is.deferred.add(r);
        }
        return true;
    }

    // ---------------------------------------------------------------- safepoints / stop-the-world

    static final boolean PROFILE_STW = Boolean.getBoolean("difflux.profileStw");
    public static final java.util.concurrent.ConcurrentHashMap<String, java.util.concurrent.atomic.LongAdder> STW_SITES = new java.util.concurrent.ConcurrentHashMap<>();

    private static final Object LOCK = new Object();
    /** Participants currently executing island work; written under LOCK, read lock-free while spinning. */
    private static volatile int running;
    private static volatile boolean stopRequested;
    static volatile Thread stopOwner;
    /** Spin before blocking when parking or waiting for a stop (most stops last a few microseconds). */
    static final long SPIN_NANOS = Long.getLong("difflux.stwSpinNanos", 50_000L);

    private static void spinWhile(final java.util.function.BooleanSupplier cond) {
        if (SPIN_NANOS <= 0 || !cond.getAsBoolean()) {
            return;
        }
        final long deadline = System.nanoTime() + SPIN_NANOS;
        int n = 0;
        while (cond.getAsBoolean()) {
            Thread.onSpinWait();
            if ((++n & 63) == 0 && System.nanoTime() > deadline) {
                return;
            }
        }
    }

    /** Called by island code between units of work. */
    public static void safepoint() {
        if (stopRequested) {
            park();
        }
    }

    private static void park() {
        synchronized (LOCK) {
            if (!stopRequested || stopOwner == Thread.currentThread()) {
                return;
            }
            running--;
            LOCK.notifyAll();
        }
        spinWhile(() -> stopRequested);
        synchronized (LOCK) {
            while (stopRequested) {
                waitLock();
            }
            running++;
        }
    }

    private static void enter() {
        synchronized (LOCK) {
            while (stopRequested) {
                waitLock();
            }
            running++;
        }
    }

    private static void leave() {
        synchronized (LOCK) {
            running--;
            LOCK.notifyAll();
        }
    }

    private static void waitLock() {
        try {
            LOCK.wait();
        } catch (final InterruptedException ignored) {
            Thread.currentThread().interrupt();
        }
    }

    /**
     * Runs {@code op} on the calling island thread while every other island thread is parked at a safepoint.
     * Outside a parallel phase, or when already holding the world, it just runs {@code op}.
     */
    public static <T> T stopTheWorld(final Supplier<T> op) {
        if (!mustStop()) {
            return op.get();
        }
        final Thread self = Thread.currentThread();
        final long t0 = System.nanoTime();
        if (PROFILE_STW) {
            final String site = StackWalker.getInstance().walk(st -> st.skip(1).filter(f -> !f.getClassName().startsWith("difflux."))
                    .limit(4).map(f -> f.getClassName().substring(f.getClassName().lastIndexOf('.') + 1) + "." + f.getMethodName() + ":" + f.getLineNumber())
                    .reduce((a, b) -> a + " < " + b).orElse("?"));
            STW_SITES.computeIfAbsent(site, k -> new java.util.concurrent.atomic.LongAdder()).increment();
        }
        synchronized (LOCK) {
            running--;
            LOCK.notifyAll();
        }
        spinWhile(() -> stopRequested);
        synchronized (LOCK) {
            while (stopRequested) {
                waitLock();
            }
            stopRequested = true;
            stopOwner = self;
        }
        spinWhile(() -> running > 0);
        synchronized (LOCK) {
            while (running > 0) {
                waitLock();
            }
        }
        try {
            return op.get();
        } finally {
            synchronized (LOCK) {
                stopRequested = false;
                stopOwner = null;
                running++;
                stwCount++;
                stwNanos += System.nanoTime() - t0;
                LOCK.notifyAll();
            }
        }
    }

    public static void stopTheWorldRun(final Runnable op) {
        stopTheWorld(() -> {
            op.run();
            return null;
        });
    }

    // ---------------------------------------------------------------- worker pool

    private static IslandThread[] threads;
    private static Semaphore[] starts;
    private static volatile Job job;

    private static final class Job {
        final Island[] islands;
        final AtomicInteger next = new AtomicInteger();
        final CountDownLatch done;

        Job(final Island[] islands, final int workers) {
            this.islands = islands;
            this.done = new CountDownLatch(workers);
        }
    }

    /** One level's partitioned tick, between {@link #prepare} and {@link #finish}. */
    public static final class Prepared {
        Cell[] cells; // Diffract - cells of this tick; their island references are dropped in finish()
        final ServerLevel level;
        final ArrayList<Island> islands;
        final boolean tickBlockEntities;
        ArrayList<TickingBlockEntity> removedSerial;

        Prepared(final ServerLevel level, final ArrayList<Island> islands, final boolean tickBlockEntities) {
            this.level = level;
            this.islands = islands;
            this.tickBlockEntities = tickBlockEntities;
        }
    }

    /** What this tick runs (same for every island of the level). */
    private record Ctx(TickRateManager trm, boolean tickPending, ServerChunkCache.DiffluxChunkPlan plan, boolean runs,
                       boolean tickEntities, boolean tickBlockEntities) {
    }

    private static void ensurePool() {
        if (threads != null) {
            return;
        }
        threads = new IslandThread[THREADS];
        starts = new Semaphore[THREADS];
        for (int i = 0; i < THREADS; ++i) {
            final Semaphore start = new Semaphore(0);
            starts[i] = start;
            final IslandThread[] self = new IslandThread[1];
            self[0] = new IslandThread(() -> workerLoop(self[0], start), "Difflux Island #" + (i + 1));
            threads[i] = self[0];
            threads[i].start();
        }
    }

    private static void workerLoop(final IslandThread self, final Semaphore start) {
        while (true) {
            start.acquireUninterruptibly();
            final Job j = job;
            try {
                enter();
                try {
                    runIslands(j, self);
                } finally {
                    leave();
                }
            } finally {
                j.done.countDown();
            }
        }
    }

    private static void runIslands(final Job j, final IslandThread self) {
        int i;
        while ((i = j.next.getAndIncrement()) < j.islands.length) {
            final Island is = j.islands[i];
            if (self != null) {
                self.island = is;
            } else {
                mainIsland = is;
            }
            try {
                tickIsland(is, is.ctx);
            } catch (final Throwable t) {
                is.failure = t;
            } finally {
                if (self != null) {
                    self.island = null;
                } else {
                    mainIsland = null;
                }
            }
            safepoint();
        }
    }

    private static void tickIsland(final Island is, final Ctx ctx) {
        final ServerLevel level = is.level;
        if (ctx.tickPending) {
            final ArrayList<ScheduledTick<Block>> bt = is.blockTicks;
            for (int i = 0, n = bt.size(); i < n; ++i) {
                safepoint();
                final ScheduledTick<Block> t = bt.get(i);
                is.blockTickSet.remove(t);
                level.diffluxTickBlock(t.pos(), t.type());
            }
            final ArrayList<ScheduledTick<Fluid>> ft = is.fluidTicks;
            for (int i = 0, n = ft.size(); i < n; ++i) {
                safepoint();
                final ScheduledTick<Fluid> t = ft.get(i);
                is.fluidTickSet.remove(t);
                level.diffluxTickFluid(t.pos(), t.type());
            }
        }
        final ServerChunkCache.DiffluxChunkPlan plan = ctx.plan;
        if (plan.tickChunks) {
            final ServerChunkCache source = level.getChunkSource();
            final int speed = plan.tickSpeed;
            if (is.checkerAllowed && HELPERS > 0 && is.spawnChunks.size() + is.randomChunks.size() >= CHECKER_MIN_CHUNKS) {
                // Diffract - spawn attempts stay in list order on this thread: they share the per-player mob cap, and the
                // checkerboard order moved natural spawns away from the chunks that Paper serves first (mob farms halved)
                if (CHECKER_SPAWN) {
                    checkerboard(is, is.spawnChunks, c -> (((long) (c.getPos().x() >> 1)) << 32) | ((c.getPos().z() >> 1) & 0xFFFFFFFFL), 1, c -> source.diffluxTickSpawningChunk(c, plan));
                } else if (SPLIT_SPAWN && net.minecraft.world.level.NaturalSpawner.diffractCanSplit(level)) {
                    final ArrayList<LevelChunk> sc = is.spawnChunks;
                    final int n = sc.size();
                    final int[] masks = new int[n];
                    final long tickSeed = level.getRandom().nextLong();
                    flatFor(is, n, 32, (from, to) -> {
                        for (int i = from; i < to; ++i) masks[i] = source.diffractSpawnDry(sc.get(i), plan, tickSeed);
                    });
                    for (int i = 0; i < n; ++i) {
                        safepoint();
                        source.diffractTickSpawningChunk(sc.get(i), plan, masks[i], tickSeed);
                    }
                } else {
                    final ArrayList<LevelChunk> sc = is.spawnChunks;
                    for (int i = 0, n = sc.size(); i < n; ++i) {
                        safepoint();
                        source.diffluxTickSpawningChunk(sc.get(i), plan);
                    }
                }
                checkerboard(is, is.randomChunks, c -> level.tickChunk(c, speed));
            } else {
                final ArrayList<LevelChunk> sc = is.spawnChunks;
                for (int i = 0, n = sc.size(); i < n; ++i) {
                    safepoint();
                    source.diffluxTickSpawningChunk(sc.get(i), plan);
                }
                final ArrayList<LevelChunk> rc = is.randomChunks;
                for (int i = 0, n = rc.size(); i < n; ++i) {
                    safepoint();
                    level.tickChunk(rc.get(i), speed);
                }
            }
        }
        if (ctx.runs) {
            final ObjectLinkedOpenHashSet<BlockEventData> events = is.blockEvents;
            while (!events.isEmpty()) {
                safepoint();
                final BlockEventData e = events.removeFirst();
                // a piston moves blocks up to 13 away; a chain of them can walk out of the island within one tick
                final boolean ran = Reach.mustStop(level, e.pos().getX(), e.pos().getZ(), 13.0, true)
                        ? stopTheWorld(() -> level.diffluxRunBlockEvent(e)) : level.diffluxRunBlockEvent(e);
                if (!ran) {
                    is.rescheduleEvents.add(e);
                }
            }
        }
        if (ctx.tickEntities) {
            final TickRateManager trm = ctx.trm;
            final ArrayList<Entity> entities = is.entities;
            if (is.checkerAllowed && HELPERS > 0 && entities.size() >= CHECKER_MIN_ENTITIES) {
                checkerboard(is, entities, e -> (((long) (e.getBlockX() >> ENTITY_CELL_SHIFT)) << 32) | ((e.getBlockZ() >> ENTITY_CELL_SHIFT) & 0xFFFFFFFFL),
                        ENTITY_CELL_SHIFT - 4, e -> level.diffluxTickListedEntity(e, trm));
            } else {
                for (int i = 0, n = entities.size(); i < n; ++i) {
                    safepoint();
                    level.diffluxTickListedEntity(entities.get(i), trm);
                }
            }
        }
        if (ctx.tickBlockEntities) {
            final boolean runs = level.tickRateManager().runsNormally();
            final ArrayList<TickingBlockEntity> tickers = is.tickers;
            if (is.checkerAllowed && HELPERS > 0 && tickers.size() >= CHECKER_MIN_BLOCK_ENTITIES) {
                checkerboard(is, tickers, t -> (((long) (t.getPos().getX() >> ENTITY_CELL_SHIFT)) << 32) | ((t.getPos().getZ() >> ENTITY_CELL_SHIFT) & 0xFFFFFFFFL),
                        ENTITY_CELL_SHIFT - 4, t -> level.diffluxTickBlockEntity(t, runs, is.removedTickers));
            } else {
                for (int i = 0, n = tickers.size(); i < n; ++i) {
                    safepoint();
                    level.diffluxTickBlockEntity(tickers.get(i), runs, is.removedTickers);
                }
            }
        }
    }

    // ---------------------------------------------------------------- checkerboard chunk ticks (crowd multicore)

    /**
     * Helper threads for parallel phases inside one island. Chunk ticks (natural spawning, random ticks) reach at
     * most ~20 blocks from their chunk (spawn packs) and read little beyond. So inside an island, chunks are grouped
     * into 2x2-chunk sub-cells coloured in a 2x2 pattern; sub-cells of one colour are at least 32 blocks apart and
     * tick in parallel, the four colours one after another. Order inside a sub-cell is the island's order.
     */
    public static final int HELPERS = Math.max(0, Integer.getInteger("difflux.helperThreads", THREADS));
    static final int CHECKER_MIN_CHUNKS = Integer.getInteger("difflux.checkerMinChunks", 64);
    static final boolean CHECKER_SPAWN = Boolean.getBoolean("difflux.checkerSpawn"); // Diffract
    static final boolean SPLIT_SPAWN = !"false".equals(System.getProperty("diffract.splitSpawn")); // Diffract
    public static long checkerPhases;

    @FunctionalInterface
    interface ChunkBody {
        void run(LevelChunk chunk);
    }

    static final int CHECKER_MIN_ENTITIES = Integer.getInteger("difflux.checkerMinEntities", 256);
    static final int CHECKER_MIN_BLOCK_ENTITIES = Integer.getInteger("difflux.checkerMinBlockEntities", 512);
    /** Entity sub-cells are 4x4 chunks: one entity tick reaches less than 64 blocks except teleports (stopped). */
    static final int ENTITY_CELL_SHIFT = 6;

    private static final class SubPhase<T> {
        final Island island;
        final ArrayList<ArrayList<T>> cells;
        final java.util.function.Consumer<T> body;
        final AtomicInteger next = new AtomicInteger();
        int done;
        Throwable failure;

        /** Checkerboard: sub-area key of each list and the sub-area size (chunks = 1 << subShift); null otherwise. */
        long[] keys;
        int subShift = -1;

        SubPhase(final Island island, final ArrayList<ArrayList<T>> cells, final java.util.function.Consumer<T> body) {
            this.island = island;
            this.cells = cells;
            this.body = body;
        }

        void work() {
            int i;
            final int n = this.cells.size();
            while ((i = this.next.getAndIncrement()) < n) {
                try {
                    if (this.keys != null) {
                        setSub(this.keys[i], this.subShift);
                    }
                    final ArrayList<T> items = this.cells.get(i);
                    for (int k = 0, m = items.size(); k < m; ++k) {
                        safepoint();
                        this.body.accept(items.get(k));
                    }
                } catch (final Throwable t) {
                    synchronized (this) {
                        if (this.failure == null) {
                            this.failure = t;
                        }
                    }
                } finally {
                    if (this.keys != null) {
                        setSub(0L, -1);
                    }
                    synchronized (this) {
                        if (++this.done == n) {
                            this.notifyAll();
                        }
                    }
                }
            }
        }
    }

    /** Sub-area of the checkerboard item the tick thread is running (island threads keep theirs in IslandThread). */
    static long mainSubKey;
    static int mainSubShift = -1;

    static void setSub(final long key, final int shift) {
        if (Thread.currentThread() instanceof IslandThread t) {
            t.subKey = key;
            t.subShift = shift;
        } else {
            mainSubKey = key;
            mainSubShift = shift;
        }
    }

    private static final java.util.concurrent.LinkedBlockingQueue<SubPhase<?>> helperQueue = new java.util.concurrent.LinkedBlockingQueue<>();
    private static volatile boolean helpersStarted;

    private static void ensureHelpers() {
        if (helpersStarted) {
            return;
        }
        synchronized (Islands.class) {
            if (helpersStarted) {
                return;
            }
            for (int i = 0; i < HELPERS; ++i) {
                final IslandThread[] self = new IslandThread[1];
                self[0] = new IslandThread(() -> helperLoop(self[0]), "Difflux Helper #" + (i + 1));
                self[0].start();
            }
            helpersStarted = true;
        }
    }

    private static void helperLoop(final IslandThread self) {
        while (true) {
            final SubPhase<?> sp;
            try {
                sp = helperQueue.take();
            } catch (final InterruptedException e) {
                continue;
            }
            self.island = sp.island;
            enter();
            try {
                sp.work();
            } finally {
                leave();
                self.island = null;
            }
        }
    }

    /**
     * Runs {@code body} over [0, n) on the helper threads (tick threads, so packet flushing stays suspended until the
     * end of the tick, as on the main thread) and the caller. For serial-phase work whose items are independent.
     */
    public static void helperFor(final int n, final int grain, final diffluence.Workers.RangeBody body) {
        final int chunks = Math.max(1, Math.min(HELPERS + 1, (n + grain - 1) / Math.max(1, grain)));
        if (chunks <= 1 || HELPERS == 0 || PARALLEL) {
            body.run(0, n);
            return;
        }
        ensureHelpers();
        final int step = (n + chunks - 1) / chunks;
        final ArrayList<ArrayList<int[]>> ranges = new ArrayList<>(chunks);
        for (int s = 0; s < n; s += step) {
            final ArrayList<int[]> one = new ArrayList<>(1);
            one.add(new int[]{s, Math.min(n, s + step)});
            ranges.add(one);
        }
        final SubPhase<int[]> sp = new SubPhase<>(null, ranges, r -> body.run(r[0], r[1]));
        for (int h = 0, m = Math.min(HELPERS, ranges.size() - 1); h < m; ++h) {
            helperQueue.offer(sp);
        }
        sp.work();
        synchronized (sp) {
            while (sp.done < ranges.size()) {
                try {
                    sp.wait();
                } catch (final InterruptedException ignored) {
                    Thread.currentThread().interrupt();
                }
            }
        }
        if (sp.failure != null) {
            if (sp.failure instanceof RuntimeException re) {
                throw re;
            }
            if (sp.failure instanceof Error er) {
                throw er;
            }
            throw new RuntimeException(sp.failure);
        }
    }

    // Diffract start
    /** Like helperFor, for use inside an island phase: read-only work over [0, n) on the helper threads and the caller. */
    static void flatFor(final Island is, final int n, final int grain, final diffluence.Workers.RangeBody body) {
        final int chunks = Math.max(1, Math.min(HELPERS + 1, (n + grain - 1) / Math.max(1, grain)));
        if (chunks <= 1 || HELPERS == 0) {
            body.run(0, n);
            return;
        }
        ensureHelpers();
        final int step = (n + chunks - 1) / chunks;
        final ArrayList<ArrayList<int[]>> ranges = new ArrayList<>(chunks);
        for (int s = 0; s < n; s += step) {
            final ArrayList<int[]> one = new ArrayList<>(1);
            one.add(new int[]{s, Math.min(n, s + step)});
            ranges.add(one);
        }
        final SubPhase<int[]> sp = new SubPhase<>(is, ranges, r -> body.run(r[0], r[1]));
        for (int h = 0, m = Math.min(HELPERS, ranges.size() - 1); h < m; ++h) {
            helperQueue.offer(sp);
        }
        sp.work();
        // wait for helpers without counting as running, so a stop-the-world can proceed meanwhile (as in checkerboard)
        leave();
        synchronized (sp) {
            while (sp.done < ranges.size()) {
                try {
                    sp.wait();
                } catch (final InterruptedException ignored) {
                    Thread.currentThread().interrupt();
                }
            }
        }
        enter();
        if (sp.failure != null) {
            if (sp.failure instanceof RuntimeException re) throw re;
            if (sp.failure instanceof Error er) throw er;
            throw new RuntimeException(sp.failure);
        }
    }
    // Diffract end

    /** True inside a checkerboard sub-phase: island code that moves things far must stop the world. */
    public static boolean mustStopChecker() {
        final Island is = current();
        return is != null && is.checker && stopOwner != Thread.currentThread();
    }

    private static void checkerboard(final Island is, final ArrayList<LevelChunk> chunks, final ChunkBody body) {
        checkerboard(is, chunks, c -> (((long) (c.getPos().x() >> 1)) << 32) | ((c.getPos().z() >> 1) & 0xFFFFFFFFL), 1, body::run);
    }

    /**
     * Runs {@code body} over {@code items} as a 2x2 checkerboard of sub-cells ({@code subCell} gives the sub-cell
     * key, x in the high and z in the low 32 bits): the four colours one after another, the sub-cells of one colour
     * in parallel on helper threads, items inside a sub-cell in list order.
     */
    private static <T> void checkerboard(final Island is, final List<T> items, final java.util.function.ToLongFunction<T> subCell,
                                         final int subShift, final java.util.function.Consumer<T> body) {
        if (items.isEmpty()) {
            return;
        }
        ensureHelpers();
        @SuppressWarnings("unchecked")
        final ArrayList<ArrayList<T>>[] byColour = new ArrayList[4];
        final it.unimi.dsi.fastutil.longs.LongArrayList[] keysByColour = new it.unimi.dsi.fastutil.longs.LongArrayList[4];
        final it.unimi.dsi.fastutil.longs.Long2ObjectOpenHashMap<ArrayList<T>> sub = new it.unimi.dsi.fastutil.longs.Long2ObjectOpenHashMap<>();
        for (int c = 0; c < 4; ++c) {
            byColour[c] = new ArrayList<>();
            keysByColour[c] = new it.unimi.dsi.fastutil.longs.LongArrayList();
        }
        long lastKey = Long.MIN_VALUE;
        ArrayList<T> last = null;
        for (int i = 0, n = items.size(); i < n; ++i) {
            final T it = items.get(i);
            final long key = subCell.applyAsLong(it);
            ArrayList<T> list = key == lastKey ? last : sub.get(key);
            if (list == null) {
                list = new ArrayList<>(8);
                sub.put(key, list);
                final int sx = (int) (key >> 32), sz = (int) key;
                byColour[(sx & 1) | ((sz & 1) << 1)].add(list);
                keysByColour[(sx & 1) | ((sz & 1) << 1)].add(key);
            }
            list.add(it);
            lastKey = key;
            last = list;
        }
        is.checker = true;
        try {
            for (int c = 0; c < 4; ++c) {
                final ArrayList<ArrayList<T>> cells = byColour[c];
                if (cells.isEmpty()) {
                    continue;
                }
                final SubPhase<T> sp = new SubPhase<>(is, cells, body);
                sp.keys = keysByColour[c].toLongArray();
                sp.subShift = subShift;
                final int helpers = Math.min(HELPERS, cells.size() - 1);
                for (int h = 0; h < helpers; ++h) {
                    helperQueue.offer(sp);
                }
                sp.work();
                // wait for helpers without counting as running, so a stop-the-world can proceed meanwhile
                leave();
                synchronized (sp) {
                    while (sp.done < cells.size()) {
                        try {
                            sp.wait();
                        } catch (final InterruptedException ignored) {
                            Thread.currentThread().interrupt();
                        }
                    }
                }
                enter();
                is.runPendingNavigation();
                checkerPhases++;
                if (sp.failure != null) {
                    if (sp.failure instanceof RuntimeException re) {
                        throw re;
                    }
                    if (sp.failure instanceof Error er) {
                        throw er;
                    }
                    throw new RuntimeException(sp.failure);
                }
            }
        } finally {
            is.checker = false;
        }
    }

    // ---------------------------------------------------------------- partition

    private static final ArrayList<Cell> active = new ArrayList<>();
    private static int[] idx = new int[1024];

    private static long lastKey;
    private static Cell lastCell;
    private static ServerLevel lastLevel;

    private static int cell(final ServerLevel level, final int chunkX, final int chunkZ) {
        final long key = ((long) (chunkX >> CELL_SHIFT) << 32) | ((chunkZ >> CELL_SHIFT) & 0xFFFFFFFFL);
        final Cell last = lastCell;
        if (last != null && key == lastKey && lastLevel == level && last.stamp == level.diffluxStamp) {
            return last.index; // consecutive items are usually in the same cell
        }
        Cell c = level.diffluxCells.get(key);
        if (c == null) {
            c = new Cell(key);
            level.diffluxCells.put(key, c);
        }
        if (c.stamp != level.diffluxStamp) {
            c.stamp = level.diffluxStamp;
            c.index = active.size();
            c.parent = c.index;
            active.add(c);
        }
        lastKey = key;
        lastCell = c;
        lastLevel = level;
        return c.index;
    }

    /** {@link #cell} for a chunk, with the cell object cached on the chunk (no hashing per tick). */
    private static int chunkCell(final ServerLevel level, final LevelChunk chunk) {
        Cell c = chunk.diffluxCell;
        if (c == null) {
            final int x = chunk.getPos().x(), z = chunk.getPos().z();
            final long key = ((long) (x >> CELL_SHIFT) << 32) | ((z >> CELL_SHIFT) & 0xFFFFFFFFL);
            c = level.diffluxCells.get(key);
            if (c == null) {
                c = new Cell(key);
                level.diffluxCells.put(key, c);
            }
            chunk.diffluxCell = c;
        }
        if (c.stamp != level.diffluxStamp) {
            c.stamp = level.diffluxStamp;
            c.index = active.size();
            c.parent = c.index;
            active.add(c);
        }
        return c.index;
    }

    /** {@link #cell} for an entity, with the cell cached on the entity (entities rarely change cells). */
    private static int entityCell(final ServerLevel level, final Entity e) {
        final int cx = e.getBlockX() >> 4, cz = e.getBlockZ() >> 4;
        final long key = ((long) (cx >> CELL_SHIFT) << 32) | ((cz >> CELL_SHIFT) & 0xFFFFFFFFL);
        Cell c = e.diffluxCell;
        if (c == null || c.key != key || c.level != level) {
            c = level.diffluxCells.get(key);
            if (c == null) {
                c = new Cell(key);
                level.diffluxCells.put(key, c);
            }
            c.level = level;
            e.diffluxCell = c;
        }
        if (c.stamp != level.diffluxStamp) {
            c.stamp = level.diffluxStamp;
            c.index = active.size();
            c.parent = c.index;
            active.add(c);
        }
        return c.index;
    }

    private static int find(int x) {
        while (active.get(x).parent != x) {
            final Cell c = active.get(x);
            c.parent = active.get(c.parent).parent;
            x = c.parent;
        }
        return x;
    }

    private static void union(final int a, final int b) {
        final int ra = find(a), rb = find(b);
        if (ra != rb) {
            active.get(Math.max(ra, rb)).parent = Math.min(ra, rb);
        }
    }

    /** Run the island phases of all worlds as one parallel phase (Overworld, Nether, End together). */
    public static final boolean JOINT_WORLDS = ENABLED && Boolean.parseBoolean(System.getProperty("difflux.jointWorlds", "true"));

    /** Island mode is used unless the level had fewer than two islands recently, or redstone is not vanilla. */
    public static boolean wantIslandMode(final ServerLevel level) {
        if (!ENABLED || THREADS < 1) {
            return false;
        }
        if (level.paperConfig().misc.redstoneImplementation != io.papermc.paper.configuration.WorldConfiguration.Misc.RedstoneImplementation.VANILLA) {
            return false; // Eigencraft/Alternate Current keep per-level wire state
        }
        if (level.diffluxIslandRecheck > 0) {
            level.diffluxIslandRecheck--;
            serialPhases++;
            return false;
        }
        return true;
    }

    /** Partitions the per-position work of one level tick into islands; run with {@link #runPrepared}. */
    public static Prepared prepare(final ServerLevel level, final TickRateManager trm, final boolean tickPending,
                                   final ServerChunkCache.DiffluxChunkPlan plan, final boolean runs,
                                   final boolean tickEntities, final boolean tickBlockEntities) {
        final long p0 = System.nanoTime();
        if (mainThread == null) {
            mainThread = Thread.currentThread();
        }
        level.diffluxStamp++;
        active.clear();
        level.diffluencePlayerIndex.prepareForIslands(); // build the nearest-player index now; islands only read it

        // 1. collect every unit of work, in vanilla order per kind
        final ArrayList<ScheduledTick<Block>> bt = new ArrayList<>();
        final ArrayList<ScheduledTick<Fluid>> ft = new ArrayList<>();
        if (tickPending) {
            ScheduledTick<Block> b;
            while ((b = level.diffluxBlockTicks().diffluxPollCollected()) != null) {
                bt.add(b);
            }
            ScheduledTick<Fluid> f;
            while ((f = level.diffluxFluidTicks().diffluxPollCollected()) != null) {
                ft.add(f);
            }
        }
        final ArrayList<BlockEventData> ev = new ArrayList<>();
        if (runs) {
            level.diffluxDrainBlockEvents(ev::add);
        }
        final ArrayList<Entity> ents = new ArrayList<>();
        if (tickEntities) {
            level.diffluxForEachTickingEntity(ents::add);
        }
        // only block entities in block-ticking chunks belong to islands: loaded-but-not-ticking chunks (view distance
        // beyond simulation distance) would otherwise glue far-apart islands together. The rest are only checked for
        // removal here, as vanilla's loop does for them.
        final List<TickingBlockEntity> allTickers = tickBlockEntities ? level.diffluxBlockEntityTickers() : List.of();
        final ArrayList<TickingBlockEntity> tickers = new ArrayList<>(allTickers.size());
        final ArrayList<TickingBlockEntity> removedSerial = new ArrayList<>();
        long lastChunk = Long.MIN_VALUE;
        boolean lastTicks = false;
        for (int i = 0, n0 = allTickers.size(); i < n0; ++i) {
            final TickingBlockEntity t = allTickers.get(i);
            if (t.isRemoved()) {
                removedSerial.add(t);
                continue;
            }
            final LevelChunk owner = t.diffluxChunk();
            if (owner != null) { // no hash lookup: ask the ticker's own chunk holder
                final ca.spottedleaf.moonrise.patches.chunk_system.scheduling.NewChunkHolder holder = owner.moonrise$getChunkHolder();
                if (holder != null && holder.isTickingReady() && owner.getLevel() == level) {
                    tickers.add(t);
                }
                continue;
            }
            final BlockPos p = t.getPos();
            final long chunk = net.minecraft.world.level.ChunkPos.pack(p.getX() >> 4, p.getZ() >> 4);
            if (chunk != lastChunk) { // tickers of one chunk are usually adjacent in the list
                lastChunk = chunk;
                lastTicks = level.shouldTickBlocksAt(chunk);
            }
            if (lastTicks) {
                tickers.add(t);
            }
        }

        final int nBt = bt.size(), nFt = ft.size(), nSp = plan.tickChunks ? plan.spawningCount : 0,
                nRc = plan.tickChunks ? plan.tickingCount : 0, nEv = ev.size(), nEn = ents.size(), nBe = tickers.size();
        final int total = nBt + nFt + nSp + nRc + nEv + nEn + nBe;
        if (idx.length < total) {
            idx = new int[Math.max(total, idx.length * 2)];
        }
        int n = 0;
        for (int i = 0; i < nBt; ++i) {
            final BlockPos p = bt.get(i).pos();
            idx[n++] = cell(level, p.getX() >> 4, p.getZ() >> 4);
        }
        for (int i = 0; i < nFt; ++i) {
            final BlockPos p = ft.get(i).pos();
            idx[n++] = cell(level, p.getX() >> 4, p.getZ() >> 4);
        }
        for (int i = 0; i < nSp; ++i) {
            idx[n++] = chunkCell(level, plan.spawning[i]);
        }
        for (int i = 0; i < nRc; ++i) {
            idx[n++] = chunkCell(level, plan.ticking[i]);
        }
        for (int i = 0; i < nEv; ++i) {
            final BlockPos p = ev.get(i).pos();
            idx[n++] = cell(level, p.getX() >> 4, p.getZ() >> 4);
        }
        for (int i = 0; i < nEn; ++i) {
            idx[n++] = entityCell(level, ents.get(i));
        }
        for (int i = 0; i < nBe; ++i) {
            final TickingBlockEntity t = tickers.get(i);
            final LevelChunk owner = t.diffluxChunk();
            if (owner != null) {
                idx[n++] = chunkCell(level, owner);
            } else {
                final BlockPos p = t.getPos();
                idx[n++] = cell(level, p.getX() >> 4, p.getZ() >> 4);
            }
        }

        // 2. connect cells that touch (8-neighbourhood)
        final int cells = active.size();
        for (int c = 0; c < cells; ++c) {
            final Cell cl = active.get(c);
            for (int dx = 0; dx <= 1; ++dx) {
                for (int dz = -1; dz <= 1; ++dz) {
                    if (dx == 0 && dz <= 0) {
                        continue; // each pair once
                    }
                    final Cell o = level.diffluxCells.get(((long) (cl.x + dx) << 32) | ((cl.z + dz) & 0xFFFFFFFFL));
                    if (o != null && o.stamp == level.diffluxStamp) {
                        union(c, o.index);
                    }
                }
            }
        }

        // 3. islands
        final int[] islandOfRoot = new int[cells];
        Arrays.fill(islandOfRoot, -1);
        final int[] islandOfCell = new int[cells];
        final ArrayList<Island> islands = new ArrayList<>();
        for (int c = 0; c < cells; ++c) {
            final int r = find(c);
            int is = islandOfRoot[r];
            if (is < 0) {
                is = islands.size();
                islandOfRoot[r] = is;
                islands.add(new Island(level));
            }
            islandOfCell[c] = is;
        }
        if (islands.isEmpty()) {
            islands.add(new Island(level));
        }
        for (int c = 0; c < cells; ++c) {
            active.get(c).island = islands.get(islandOfCell[c]);
        }

        // 4. distribute (order within each kind is kept)
        n = 0;
        for (int i = 0; i < nBt; ++i) {
            final Island is = islands.get(islandOfCell[idx[n++]]);
            final ScheduledTick<Block> t = bt.get(i);
            is.blockTicks.add(t);
            is.blockTickSet.add(t);
            is.work += 2;
        }
        for (int i = 0; i < nFt; ++i) {
            final Island is = islands.get(islandOfCell[idx[n++]]);
            final ScheduledTick<Fluid> t = ft.get(i);
            is.fluidTicks.add(t);
            is.fluidTickSet.add(t);
            is.work += 2;
        }
        for (int i = 0; i < nSp; ++i) {
            final Island is = islands.get(islandOfCell[idx[n++]]);
            is.spawnChunks.add(plan.spawning[i]);
            is.work += 3;
        }
        for (int i = 0; i < nRc; ++i) {
            final Island is = islands.get(islandOfCell[idx[n++]]);
            is.randomChunks.add(plan.ticking[i]);
            is.work += 2;
        }
        for (int i = 0; i < nEv; ++i) {
            islands.get(islandOfCell[idx[n++]]).blockEvents.add(ev.get(i));
        }
        for (int i = 0; i < nEn; ++i) {
            final Island is = islands.get(islandOfCell[idx[n++]]);
            final Entity e = ents.get(i);
            is.entities.add(e);
            if (e instanceof Mob mob) {
                is.mobs.add(mob);
            }
            is.work += 8;
        }
        for (int i = 0; i < nBe; ++i) {
            final Island is = islands.get(islandOfCell[idx[n++]]);
            is.tickers.add(tickers.get(i));
            is.work += 1;
        }
        final Ctx ctx = new Ctx(trm, tickPending, plan, runs, tickEntities, tickBlockEntities);
        for (final Island is : islands) {
            is.ctx = ctx;
        }
        if (tickBlockEntities) {
            level.diffluxBeginParallelBlockEntities();
        }
        partitionNanos += System.nanoTime() - p0;
        final Prepared prepared = new Prepared(level, islands, tickBlockEntities);
        prepared.removedSerial = removedSerial;
        prepared.cells = active.toArray(new Cell[0]);
        return prepared;
    }

    /** Runs the islands of every prepared level together (one parallel phase across worlds). */
    public static void runPrepared(final List<Prepared> levels) {
        final long r0 = System.nanoTime();
        final ArrayList<Island> all = new ArrayList<>();
        for (final Prepared p : levels) {
            all.addAll(p.islands);
        }
        final Island[] sorted = all.toArray(new Island[0]);
        Arrays.sort(sorted, (a, b) -> Integer.compare(b.work, a.work));
        long total = 0;
        for (final Island is : sorted) {
            total += is.work;
        }
        for (final Island is : sorted) {
            is.checkerAllowed = (long) is.work * (THREADS + 1) >= total;
        }
        if (mainThread == null) {
            mainThread = Thread.currentThread();
        }
        final int workers = Math.min(THREADS, sorted.length - 1);
        final Job j = new Job(sorted, workers);
        if (workers > 0) {
            ensurePool();
        }
        job = j;
        PARALLEL = true;
        try {
            for (int w = 0; w < workers; ++w) {
                starts[w].release();
            }
            enter();
            try {
                runIslands(j, null);
            } finally {
                leave();
            }
            boolean interrupted = false;
            while (true) {
                try {
                    j.done.await();
                    break;
                } catch (final InterruptedException e) {
                    interrupted = true;
                }
            }
            if (interrupted) {
                Thread.currentThread().interrupt();
            }
        } finally {
            PARALLEL = false;
            job = null;
        }
        lastJointIslands = sorted.length;
        if (sorted.length >= 2) {
            parallelPhases++;
            islandSum += sorted.length;
        }
        maxIslands = Math.max(maxIslands, sorted.length);
        phaseNanos += System.nanoTime() - r0;
    }

    /** After {@link #runPrepared}: replays the level's deferred bookkeeping in island order; rethrows failures. */
    public static void finish(final Prepared p) {
        final ServerLevel level = p.level;
        // Diffract - the world grid outlives the tick: without this every cell kept the island (and all its mobs) of the last
        // tick it was active in, so exploring players leaked removed entities
        for (final Cell c : p.cells) c.island = null;
        final ArrayList<Island> islands = p.islands;
        Throwable failure = null;
        final ArrayList<BlockEventData> requeue = new ArrayList<>();
        for (final Island is : islands) {
            final ArrayList<Runnable> d = is.deferred;
            for (int i = 0; i < d.size(); ++i) {
                d.get(i).run();
            }
            deferred += d.size();
            requeue.addAll(is.rescheduleEvents);
            requeue.addAll(is.blockEvents); // queued after the island's block-event phase: next tick, as in vanilla
            if (failure == null && is.failure != null) {
                failure = is.failure;
            }
        }
        if (!requeue.isEmpty()) {
            level.diffluxRequeueBlockEvents(requeue);
        }
        if (p.tickBlockEntities) {
            final ReferenceOpenHashSet<TickingBlockEntity> removed = new ReferenceOpenHashSet<>();
            if (p.removedSerial != null) {
                removed.addAll(p.removedSerial);
            }
            for (final Island is : islands) {
                removed.addAll(is.removedTickers);
            }
            level.diffluxEndParallelBlockEntities(removed);
        }
        level.diffluxLastIslands = islands.size();
        if (islands.size() < 2 && lastJointIslands < 2) {
            level.diffluxIslandRecheck = RECHECK_TICKS;
            serialPhases++;
        }
        if (failure != null) {
            LOGGER.error("Exception in island tick", failure);
            if (failure instanceof RuntimeException re) {
                throw re;
            }
            if (failure instanceof Error er) {
                throw er;
            }
            throw new RuntimeException(failure);
        }
    }

    public static String stwSites() {
        final StringBuilder sb = new StringBuilder();
        STW_SITES.entrySet().stream().sorted((a, b) -> Long.compare(b.getValue().sum(), a.getValue().sum())).limit(15)
                .forEach(e -> sb.append("\n  ").append(e.getValue().sum()).append("  ").append(e.getKey()));
        return sb.toString();
    }

    public static String statsLine() {
        return "islands enabled=" + ENABLED + " threads=" + THREADS + " parallelPhases=" + parallelPhases
                + " serialPhases=" + serialPhases + " avgIslands=" + String.format("%.2f", islandSum / (double) Math.max(1, parallelPhases))
                + " maxIslands=" + maxIslands + " stw=" + stwCount + " stwMs=" + String.format("%.1f", stwNanos / 1e6)
                + " deferred=" + deferred + " partitionMs=" + String.format("%.1f", partitionNanos / 1e6)
                + " phaseMs=" + String.format("%.1f", phaseNanos / 1e6) + " checkerPhases=" + checkerPhases + " helpers=" + HELPERS
                + (Reach.CHECK ? " " + Reach.summary() : "");
    }
}
