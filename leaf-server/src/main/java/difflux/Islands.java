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
 * <p>Island code reads and changes the world at most 64 blocks past its own cells (see {@link Reach}); whatever
 * reaches further (teleports, portals, commands, chunk loads, long searches, big explosions, ...) and every plugin
 * event that has listeners run while every other island is stopped at a safepoint ({@link #stopTheWorld}), so they
 * see a quiescent world, as on Paper.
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
    public static final int THREADS = Math.max(0, Integer.getInteger("difflux.islandThreads", Cpu.defaultIslandThreads()));
    /** Cell edge = 2^CELL_SHIFT chunks. */
    static final int CELL_SHIFT = Math.max(3, Math.min(8, Integer.getInteger("difflux.islandCellShift", 3))); // Reach assumes >= 3
    /** After a tick with fewer than two islands, use the serial Paper path for this many ticks. */
    static final int RECHECK_TICKS = 20;

    /** Key of the cell (x, z) in {@code ServerLevel.diffluxCells}: x in the high, z in the low 32 bits. */
    static long cellKey(final int cellX, final int cellZ) {
        return ((long) cellX << 32) | (cellZ & 0xFFFFFFFFL);
    }

    /** True while a parallel phase runs. */
    public static volatile boolean PARALLEL;
    static Thread mainThread;
    static volatile Island mainIsland;
    /** The tick thread is doing island work (counted in {@code running}); island threads keep this in IslandThread. */
    static volatile boolean mainWorking;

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
        /** Pruned from the level's grid: chunk and entity caches must look the cell up again. */
        boolean removed;

        Cell(final long key) {
            this.key = key;
            this.x = (int) (key >> 32);
            this.z = (int) key;
        }
    }

    public static final class Island {
        public final ServerLevel level;
        /** Unique per island and tick, never 0 (the read check caches it per chunk, see Reach.mustStopRead). */
        final int reachId = nextReachId();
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
        final ArrayList<Deferred> deferred = new ArrayList<>();
        /** 0 = before the entity step, 1 = entity step started, 2 = block-entity step started. */
        volatile int stage;
        int work;
        /** A player whose mob cap this island's spawns count against is also in range of another spawning island. */
        boolean sharesPlayers;
        Throwable failure;
        /** First failure of this island's deferred bookkeeping (see {@link #replay}). */
        Throwable replayFailure;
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

        /** Block changes seen during a checkerboard sub-phase whose path check waits until the colour is done. */
        private final ArrayList<BlockPos> pendingPathChecks = new ArrayList<>();

        /** During a checkerboard sub-phase the path check for a changed block waits until the colour is done. */
        public boolean deferPathCheck(final BlockPos pos) {
            if (!this.checker) {
                return false;
            }
            synchronized (this.pendingPathChecks) {
                this.pendingPathChecks.add(pos.immutable());
            }
            return true;
        }

        void runPendingNavigation() {
            final ArrayList<BlockPos> checks;
            synchronized (this.pendingPathChecks) {
                checks = this.pendingPathChecks.isEmpty() ? null : new ArrayList<>(this.pendingPathChecks);
                this.pendingPathChecks.clear();
            }
            if (checks != null) {
                for (final BlockPos pos : checks) {
                    this.level.diffluxUpdateNavigations(pos, this);
                }
            }
            final ArrayList<net.minecraft.world.entity.ai.navigation.PathNavigation> nav;
            synchronized (this.pendingNavigation) {
                if (this.pendingNavigation.isEmpty()) {
                    return;
                }
                nav = new ArrayList<>(this.pendingNavigation);
                this.pendingNavigation.clear();
            }
            final it.unimi.dsi.fastutil.objects.ReferenceLinkedOpenHashSet<net.minecraft.world.entity.ai.navigation.PathNavigation> unique =
                    new it.unimi.dsi.fastutil.objects.ReferenceLinkedOpenHashSet<>(nav);
            for (final var n : unique) {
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

        /** Vanilla's handlingTick: true from the tick's start until the block events are done. */
        public boolean handlingTick() {
            return this.stage == 0;
        }

        private <T> void addLate(final ArrayList<T> list, final T item) {
            if (this.checker) {
                synchronized (list) {
                    list.add(item);
                }
            } else {
                list.add(item);
            }
        }
    }

    private record Deferred(long seq, Runnable task, Island island) {
    }

    private static int reachIds;

    private static int nextReachId() {
        int id;
        do {
            id = ++reachIds; // islands are created by the tick thread only
        } while (id == 0);
        return id;
    }

    private static final java.util.concurrent.atomic.AtomicLong DEFER_SEQ = new java.util.concurrent.atomic.AtomicLong();

    /** The island whose cells contain chunk (chunkX, chunkZ) this tick; else the calling island if it is in the level. */
    static Island islandAt(final ServerLevel level, final int chunkX, final int chunkZ) {
        final Cell c = level.diffluxCells.get(cellKey(chunkX >> CELL_SHIFT, chunkZ >> CELL_SHIFT));
        if (c != null && c.stamp == level.diffluxStamp && c.island != null) {
            return c.island;
        }
        final Island cur = current();
        return cur != null && cur.level == level ? cur : null;
    }

    /** LevelTicks.willTickThisTick during a parallel phase: asks the island that owns the position. */
    public static boolean willTickThisTick(final LevelTicks<?> ticks, final BlockPos pos, final ScheduledTick<?> probe) {
        ServerLevel level = current().level;
        if (ticks != level.diffluxBlockTicks() && ticks != level.diffluxFluidTicks()) { // a block change in another world (portal)
            level = levelOf(ticks, level);
            if (level == null) {
                return false;
            }
        }
        final Island is = islandAt(level, pos.getX() >> 4, pos.getZ() >> 4);
        return is != null && is.willTick(ticks, probe);
    }

    private static ServerLevel levelOf(final LevelTicks<?> ticks, final ServerLevel any) {
        for (final ServerLevel level : any.getServer().getAllLevels()) {
            if (ticks == level.diffluxBlockTicks() || ticks == level.diffluxFluidTicks()) {
                return level;
            }
        }
        return null;
    }

    /** ServerLevel.isHandlingTick during a parallel phase (per island, as vanilla's flag per tick); null outside. */
    public static Boolean handlingTick(final ServerLevel level) {
        final Island is = current();
        return is != null && is.level == level ? is.handlingTick() : null;
    }

    /**
     * An entity started ticking during the parallel phase (spawned by a block tick, a random tick, natural spawning, a
     * block event, ...). Vanilla adds it to the entity tick list at once, so it ticks this tick if that happens before
     * the entity loop: the island that owns its position takes it if its entity step hasn't started.
     */
    public static void lateTickingEntity(final ServerLevel level, final Entity entity) {
        final Island is = islandAt(level, entity.getBlockX() >> 4, entity.getBlockZ() >> 4);
        if (is != null && is.stage == 0 && is.ctx != null && is.ctx.tickEntities) {
            is.addLate(is.entities, entity);
        }
    }

    /** A mob joined the level during the parallel phase: vanilla adds it to navigatingMobs at once. */
    public static void lateMob(final ServerLevel level, final Mob mob) {
        final Island is = islandAt(level, mob.getBlockX() >> 4, mob.getBlockZ() >> 4);
        if (is != null) {
            is.addLate(is.mobs, mob);
        }
    }

    /**
     * A block entity ticker was added during the parallel phase. Vanilla puts it straight into the ticker list unless
     * the block-entity loop is running, so it ticks this tick if created before that loop (a piston's moving block
     * from a block event, for example): the island that owns its position takes it if its block-entity step hasn't
     * started. It also goes to the pending list, which keeps it for the next ticks.
     */
    public static void lateTicker(final ServerLevel level, final TickingBlockEntity ticker) {
        final BlockPos pos = ticker.getPos();
        final Island is = islandAt(level, pos.getX() >> 4, pos.getZ() >> 4);
        if (is != null && is.stage < 2 && is.ctx != null && is.ctx.tickBlockEntities) {
            is.addLate(is.tickers, ticker);
        }
    }

    // ---------------------------------------------------------------- natural spawning across islands

    /** True when natural spawning of this thread's island must run under the level's spawn lock ({@link #spawnLocked}). */
    public static boolean mustLockSpawns() {
        final Island is = PARALLEL ? current() : null;
        return is != null && is.sharesPlayers && stopOwner != Thread.currentThread();
    }

    /**
     * Natural spawning checks the per-player mob caps and then spawns a pack. Two islands near the same player must
     * not interleave those steps (both would see room and overshoot the cap), so {@code body} runs under the level's
     * spawn lock if such a player exists. A thread waiting for the lock still parks for a stop, so a lock holder that stops the world can't
     * deadlock with it.
     */
    public static void spawnLocked(final java.util.concurrent.locks.ReentrantLock lock, final Runnable body) {
        final Island is = PARALLEL ? current() : null;
        if (is == null || !is.sharesPlayers || stopOwner == Thread.currentThread()) {
            body.run();
            return;
        }
        boolean interrupted = false;
        while (true) {
            try {
                if (lock.tryLock(20, java.util.concurrent.TimeUnit.MICROSECONDS)) {
                    break;
                }
            } catch (final InterruptedException e) {
                interrupted = true;
            }
            pausePoint();
        }
        try {
            body.run();
        } finally {
            lock.unlock();
            reinterrupt(interrupted);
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
        final Cell c = level.diffluxCells.get(cellKey(chunkX >> CELL_SHIFT, chunkZ >> CELL_SHIFT));
        return c != null && c.stamp == level.diffluxStamp && c.island == is;
    }

    public static boolean owns(final ServerLevel level, final int minChunkX, final int minChunkZ, final int maxChunkX, final int maxChunkZ) {
        // ownership is per cell: one check per cell instead of per chunk
        for (int x = minChunkX >> CELL_SHIFT, x1 = maxChunkX >> CELL_SHIFT; x <= x1; ++x) {
            for (int z = minChunkZ >> CELL_SHIFT, z1 = maxChunkZ >> CELL_SHIFT; z <= z1; ++z) {
                if (!owns(level, x << CELL_SHIFT, z << CELL_SHIFT)) {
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

    /**
     * An entity moved more than 12 blocks. If that happened during a pause (a plugin teleporting a mob from a
     * listener, for example), the entity may now be outside the area of the island or sub-area that ticks it this
     * phase, so its tick runs with the world paused (see PluginSafety.mustStopForEntity).
     */
    public static void movedFar(final net.minecraft.world.entity.Entity e) {
        if (stopOwner == Thread.currentThread() && e.level() instanceof ServerLevel level) {
            e.diffluxDisplaced = level.diffluxStamp;
        }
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
        final Deferred d = new Deferred(DEFER_SEQ.incrementAndGet(), r, is);
        if (is.checker) {
            synchronized (is.deferred) {
                is.deferred.add(d);
            }
        } else {
            is.deferred.add(d);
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
    /** Longest spin before blocking when parking or waiting for a stop. */
    static final long SPIN_NANOS = Long.getLong("difflux.stwSpinNanos", 50_000L);
    /** Average stop length (updated under LOCK): parked threads spin about that long, never more than SPIN_NANOS. */
    private static volatile long avgStopNanos = 5_000L;

    private static void spinWhile(final java.util.function.BooleanSupplier cond) {
        spinWhile(cond, SPIN_NANOS);
    }

    private static void spinWhile(final java.util.function.BooleanSupplier cond, final long maxNanos) {
        if (maxNanos <= 0 || !cond.getAsBoolean()) {
            return;
        }
        final long deadline = System.nanoTime() + maxNanos;
        int n = 0;
        while (cond.getAsBoolean()) {
            Thread.onSpinWait();
            if ((++n & 63) == 0 && System.nanoTime() > deadline) {
                return;
            }
        }
    }

    /**
     * Called by island code that waits in the middle of a unit of work (for the spawn lock, the plugin lock): parks
     * for another thread's pause, but never ends a pause this thread keeps (unlike {@link #safepoint}).
     */
    public static void pausePoint() {
        if (stopRequested && stopOwner != Thread.currentThread()) {
            park(true);
        }
        if (abort) {
            throw ABORTED;
        }
    }

    /** Called by island code between units of work. */
    public static void safepoint() {
        if (stickyOwner == Thread.currentThread()) {
            releaseSticky(); // a pause kept since the last unit of work ends here
        }
        if (FUZZ) {
            fuzz();
        }
        if (stopRequested) {
            park(false);
        }
        setEscaped(Thread.currentThread(), false);
        if (abort) {
            throw ABORTED;
        }
    }

    /**
     * Set when an island fails: the other islands stop at their next safepoint, as Paper's tick stops at the error,
     * and the failure is thrown after the phase (the server crashes as it would on Paper).
     */
    private static volatile boolean abort;

    private static final class IslandAbort extends RuntimeException {
        IslandAbort() {
            super("island phase aborted after a failure in another island", null, false, false);
        }
    }

    private static final IslandAbort ABORTED = new IslandAbort();

    /**
     * {@code -Ddifflux.fuzz=true} (testing only): island threads stop for random short moments at safepoints, stops and
     * phase starts, so races and deadlocks that need unlucky timing show up in tests. Results must not change.
     */
    static final boolean FUZZ = Boolean.getBoolean("difflux.fuzz");

    static void fuzz() {
        final java.util.concurrent.ThreadLocalRandom r = java.util.concurrent.ThreadLocalRandom.current();
        final int k = r.nextInt(256);
        if (k == 0) {
            java.util.concurrent.locks.LockSupport.parkNanos(r.nextLong(10_000L, 200_000L));
        } else if (k < 4) {
            Thread.yield();
        } else if (k < 16) {
            final long end = System.nanoTime() + r.nextLong(500L, 20_000L);
            while (System.nanoTime() < end) {
                Thread.onSpinWait();
            }
        }
    }

    private static void setWorking(final boolean working) {
        final Thread t = Thread.currentThread();
        if (t instanceof IslandThread it) {
            it.working = working;
        } else if (t == mainThread) {
            mainWorking = working;
        }
    }

    private static boolean working(final Thread t) {
        return t instanceof IslandThread it ? it.working : t == mainThread && mainWorking;
    }

    /**
     * Parks until the current pause ends. {@code midUnit}: the thread may hold locks (it waits in the middle of a unit
     * of work, or runs on after a handoff); if the thread holding the pause waits for one of them, this thread runs on
     * until it lets go and parks again at its next block or entity access ({@link #repark}).
     */
    private static void park(final boolean midUnit) {
        final Thread self = Thread.currentThread();
        synchronized (LOCK) {
            if (!stopRequested || stopOwner == self) {
                return;
            }
            if (midUnit && waitsFor(stopOwner, self)) {
                setEscaped(self, true);
                escapes++;
                return;
            }
            running--;
            setWorking(false);
            PARKED.add(self.threadId());
            LOCK.notifyAll();
        }
        if (!midUnit) {
            spinWhile(() -> stopRequested, Math.min(SPIN_NANOS, 2 * avgStopNanos));
        }
        boolean interrupted = false;
        synchronized (LOCK) {
            try {
                if (!midUnit) {
                    while (stopRequested) {
                        interrupted |= waitLock();
                    }
                } else {
                    while (stopRequested) {
                        interrupted |= waitLock(1L);
                        if (stopRequested && waitsFor(stopOwner, self)) {
                            setEscaped(self, true);
                            escapes++;
                            break;
                        }
                    }
                }
            } finally {
                PARKED.remove(self.threadId());
                running++;
                setWorking(true);
            }
        }
        reinterrupt(interrupted);
    }

    /**
     * A thread that ran on while another thread held the pause (it was handed the pause, or the pause stopped waiting
     * for it) parks here, at its next block or entity access, until that pause ends. Called by the reach checks.
     */
    public static void repark() {
        if (!stopRequested) {
            setEscaped(Thread.currentThread(), false);
            return;
        }
        final Thread self = Thread.currentThread();
        if (stopOwner == self || stickyOwner == self) {
            return;
        }
        reparks++;
        park(true);
        if (!stopRequested) {
            setEscaped(self, false);
        }
    }

    public static long escapes, reparks;
    static volatile boolean mainEscaped;

    static boolean escaped(final Thread t) {
        return t instanceof IslandThread it ? it.escaped : t == mainThread && mainEscaped;
    }

    static void setEscaped(final Thread t, final boolean v) {
        if (t instanceof IslandThread it) {
            if (it.escaped != v) {
                it.escaped = v;
            }
        } else if (t == mainThread && mainEscaped != v) {
            mainEscaped = v;
        }
    }

    private static void enter() {
        if (stopOwner == Thread.currentThread()) {
            return; // the stop owner is not counted as running (see stopTheWorld)
        }
        if (FUZZ) {
            fuzz();
        }
        boolean interrupted = false;
        synchronized (LOCK) {
            while (stopRequested) {
                interrupted |= waitLock();
            }
            running++;
            setWorking(true);
        }
        reinterrupt(interrupted);
    }

    private static void leave() {
        if (stickyOwner == Thread.currentThread()) {
            releaseSticky();
        }
        if (stopOwner == Thread.currentThread()) {
            return;
        }
        synchronized (LOCK) {
            running--;
            setWorking(false);
            LOCK.notifyAll();
        }
    }

    /**
     * Waits on LOCK (caller holds it); true if interrupted. The interrupt is restored only after the caller's loop
     * ({@link #reinterrupt}): restoring it here would make the next wait() throw at once and spin holding the lock.
     */
    private static boolean waitLock() {
        try {
            LOCK.wait();
            return false;
        } catch (final InterruptedException ignored) {
            return true;
        }
    }

    /** Waits on {@code monitor} (caller holds it); true if interrupted (see {@link #waitLock}). */
    private static boolean waitOn(final Object monitor) {
        try {
            monitor.wait();
            return false;
        } catch (final InterruptedException ignored) {
            return true;
        }
    }

    private static void reinterrupt(final boolean interrupted) {
        if (interrupted) {
            Thread.currentThread().interrupt();
        }
    }

    /**
     * Runs {@code op} on the calling island thread while every other island thread is parked at a safepoint.
     * Outside a parallel phase, or when already holding the world, it just runs {@code op}.
     */
    public static <T> T stopTheWorld(final Supplier<T> op) {
        return stopTheWorld(op, false, false);
    }

    /**
     * {@link #stopTheWorld} for a read or write past the island's limit: the pause lasts until this thread's next
     * safepoint (the end of its unit of work: one entity, one block tick), so whatever the unit does with what it read
     * also runs paused, and further far reads in it need no new pause. {@code -Ddifflux.keepPauses=false} ends it at once.
     */
    public static <T> T stopTheWorldKeep(final Supplier<T> op) {
        return stopTheWorld(op, KEEP, false);
    }

    /**
     * Plugin code under the shared plugin lock reaches past this thread's limit: pause the other islands now and keep
     * the pause until the end of this unit of work, so the rest of the plugin code sees a paused world as on Paper.
     */
    public static void escalate() {
        if (mustStop()) {
            escalations++;
            stopTheWorld(() -> null, true, true);
            if (stickyOwner == Thread.currentThread()) {
                setEscalated(true); // ends when the plugin code returns (endPluginPause), not at the end of the unit
            }
        }
    }

    private static int mainLockedDepth;
    private static boolean mainEscalated;

    static void lockedCode(final int delta) {
        final Thread t = Thread.currentThread();
        if (t instanceof IslandThread it) {
            it.lockedDepth += delta;
        } else if (t == mainThread) {
            mainLockedDepth += delta;
        }
    }

    /** This thread runs plugin code holding the shared plugin lock (nested plugin calls need no new lock or pause). */
    public static boolean holdsPluginLock() {
        if (!PARALLEL) {
            return false;
        }
        final Thread t = Thread.currentThread();
        return t instanceof IslandThread it ? it.lockedDepth > 0 : t == mainThread && mainLockedDepth > 0;
    }

    private static void setEscalated(final boolean v) {
        final Thread t = Thread.currentThread();
        if (t instanceof IslandThread it) {
            it.escalatedInPlugin = v;
        } else if (t == mainThread) {
            mainEscalated = v;
        }
    }

    /**
     * The outermost plugin call on this thread returned: a pause its code started ends here. The code around it (the
     * vanilla code that fired the event) may hold a lock that another island waits for and release it only now, so
     * that island can't start running inside the pause.
     */
    static void endPluginPause() {
        final Thread t = Thread.currentThread();
        final boolean escalated = t instanceof IslandThread it ? it.escalatedInPlugin : t == mainThread && mainEscalated;
        if (escalated) {
            setEscalated(false);
            if (stickyOwner == t) {
                releaseSticky();
            }
        }
    }

    public static long escalations;

    /** Plugin code (under the shared plugin lock) is running on this thread. */
    public static boolean inPluginCode() {
        if (!PARALLEL) {
            return false;
        }
        final Thread t = Thread.currentThread();
        return t instanceof IslandThread it ? it.pluginDepth > 0 : t == mainThread && mainPluginDepth > 0;
    }

    private static int mainPluginDepth;

    static void pluginCode(final int delta) {
        final Thread t = Thread.currentThread();
        if (t instanceof IslandThread it) {
            it.pluginDepth += delta;
        } else if (t == mainThread) {
            mainPluginDepth += delta;
        }
    }

    private static <T> T stopTheWorld(final Supplier<T> op, final boolean keep, final boolean force) {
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
        if (Reach.CHECK) {
            Reach.checkNoMonitorsHeld();
        }
        if (FUZZ) {
            fuzz();
        }
        boolean interrupted = false;
        boolean owner = false;
        boolean lockWaiters = false;
        boolean done = false;
        synchronized (LOCK) {
            running--;
            setWorking(false);
            LOCK.notifyAll();
        }
        REQUESTERS.add(self.threadId());
        long t1 = t0;
        try {
            spinWhile(() -> stopRequested);
            Thread pausedOwner = null;
            synchronized (LOCK) {
                final long waitStart = System.nanoTime();
                boolean slow = false;
                boolean suspect = false;
                while (stopRequested) {
                    interrupted |= waitLock(1L);
                    if (!stopRequested) {
                        break;
                    }
                    final long waited = System.nanoTime() - waitStart;
                    if (waited > 10_000_000L && ownerWaitsFor(self)) {
                        // the running pause waits for a lock this thread holds (a plugin that fires an event while
                        // holding a lock), seen twice: the world is paused and its owner can't move, so this thread
                        // runs now
                        if (suspect) {
                            pausedOwner = stopOwner;
                            stopOwner = self;
                            break;
                        }
                        suspect = true;
                    } else {
                        suspect = false;
                    }
                    if (!slow && waited > SLOW_STOP_NANOS) {
                        slow = true;
                        slowStops++;
                        reportSlowStop(self);
                    }
                }
                if (pausedOwner == null) {
                    stopRequested = true;
                    stopOwner = self;
                    owner = true;
                }
            }
            REQUESTERS.remove(self.threadId());
            if (pausedOwner != null) {
                handoffs++;
                reportHandoff();
                try {
                    t1 = System.nanoTime();
                    return op.get();
                } finally {
                    synchronized (LOCK) {
                        if (stopOwner == self) {
                            stopOwner = pausedOwner;
                        }
                    }
                    // the paused owner goes on once this thread lets go of its lock: this thread parks again at its
                    // next block or entity access instead of running beside it
                    setEscaped(self, true);
                }
            }
            spinWhile(() -> running > 0);
            synchronized (LOCK) {
                final long waitStart = System.nanoTime();
                boolean slow = false;
                while (running > 0) {
                    // a thread waiting for a lock this thread (or a thread that can't move before the stop ends) holds
                    // can't move either: it counts as parked, so a stop requested while holding a lock can't deadlock
                    if (running <= blockedBehindStop(self)) {
                        lockWaiters = true; // someone waits for a lock this thread holds: don't keep the pause
                        break;
                    }
                    interrupted |= waitLock(1L);
                    final long waited = System.nanoTime() - waitStart;
                    if (waited > SLOW_STOP_NANOS) {
                        if (!slow) {
                            slow = true;
                            slowStops++;
                        }
                        reportSlowStop(self); // at most once a minute
                    }
                    if (slow && waited > 2 * SLOW_STOP_NANOS && !anyRunnable(self)) {
                        // every thread left has waited 10 s for something no lock owner explains (a latch, a future,
                        // a plain wait()). A thread that is still running (slow plugin code, a database call) is
                        // waited for, as Paper's tick would. Go on rather than freeze; the threads left park at
                        // their next block or entity access, and the server stays single-threaded.
                        lockWaiters = true;
                        stuckPauses++;
                        for (final Thread t : PARTICIPANTS) {
                            if (t != self && working(t) && !PARKED.contains(t.threadId())) {
                                setEscaped(t, true);
                            }
                        }
                        fallback("a pause waited " + (2 * SLOW_STOP_NANOS / 1_000_000_000L) + " s for island threads that wait for something it can't trace", -1);
                        break;
                    }
                }
            }
            t1 = System.nanoTime();
            final T result = op.get();
            done = true;
            return result;
        } finally {
            REQUESTERS.remove(self.threadId());
            synchronized (LOCK) {
                if (owner && done && keep && (force || !lockWaiters)) {
                    // keep the pause until this thread's next safepoint: the rest of this unit of work runs paused
                    // too (see stopTheWorldKeep)
                    stickyOwner = self;
                    stickyT0 = t0;
                    stickyT1 = t1;
                    keptPauses++;
                } else if (owner) {
                    stopRequested = false;
                    stopOwner = null;
                    stwCount++;
                    final long now = System.nanoTime();
                    stwNanos += now - t0;
                    avgStopNanos += ((now - t1) - avgStopNanos) / 16;
                }
                running++;
                setWorking(true);
                LOCK.notifyAll();
            }
            reinterrupt(interrupted);
        }
    }

    /** {@code -Ddifflux.keepPauses=false}: a pause for a far read or write ends right after it (see stopTheWorldKeep). */
    static final boolean KEEP = !"false".equalsIgnoreCase(System.getProperty("difflux.keepPauses"));
    /** The thread holding a pause until its next safepoint, or null. */
    private static volatile Thread stickyOwner;
    private static long stickyT0, stickyT1;
    public static long keptPauses;

    /** Ends a pause kept since the last unit of work (called by its owner). */
    static void releaseSticky() {
        synchronized (LOCK) {
            if (stickyOwner != Thread.currentThread()) {
                return;
            }
            stickyOwner = null;
            stopRequested = false;
            stopOwner = null;
            stwCount++;
            final long now = System.nanoTime();
            stwNanos += now - stickyT0;
            avgStopNanos += ((now - stickyT1) - avgStopNanos) / 16;
            LOCK.notifyAll();
        }
    }

    /** Threads that run island work (island workers, helpers, the tick thread): checked for monitor deadlocks. */
    static final java.util.Set<Thread> PARTICIPANTS = java.util.concurrent.ConcurrentHashMap.newKeySet();
    /** Threads waiting in stopTheWorld for another thread's stop to end. */
    private static final java.util.Set<Long> REQUESTERS = java.util.concurrent.ConcurrentHashMap.newKeySet();
    private static final java.lang.management.ThreadMXBean MX = java.lang.management.ManagementFactory.getThreadMXBean();

    /** True when the thread holding the pause waits (directly or through other lock holders) for a lock {@code self} holds. */
    private static boolean ownerWaitsFor(final Thread self) {
        return waitsFor(stopOwner, self);
    }

    /** True when thread {@code o} waits (directly or through other lock holders) for a lock {@code self} holds. */
    static boolean waitsFor(final Thread o, final Thread self) {
        if (o == null || o == self) {
            return false;
        }
        long t = o.threadId();
        for (int i = 0; i < 8; ++i) {
            final java.lang.management.ThreadInfo info = MX.getThreadInfo(t);
            if (info == null || info.getLockInfo() == null || info.getLockOwnerId() < 0
                    || info.getLockInfo().getIdentityHashCode() == System.identityHashCode(LOCK)) {
                return false; // not waiting for a lock, or only for LOCK (which the caller holds while it checks)
            }
            if (info.getLockOwnerId() == self.threadId()) {
                return true;
            }
            t = info.getLockOwnerId();
        }
        return false;
    }

    public static long handoffs;
    private static final java.util.Set<String> HANDOFF_SITES = java.util.concurrent.ConcurrentHashMap.newKeySet();

    private static void reportHandoff() {
        final String site = StackWalker.getInstance().walk(st -> st.filter(f -> !f.getClassName().startsWith("difflux.")
                && !f.getClassName().startsWith("io.papermc.paper.plugin.manager") && !f.getClassName().startsWith("org.bukkit.plugin"))
                .limit(6).map(f -> f.getClassName().substring(f.getClassName().lastIndexOf('.') + 1) + "." + f.getMethodName() + ":" + f.getLineNumber())
                .reduce((a, b) -> a + " < " + b).orElse("?"));
        final int cut = site.indexOf(" < ", site.indexOf(" < ") + 3);
        if (AUTO_FALLBACK) {
            fallback("a pause was needed while holding a lock the running pause waited for", 600);
        }
        if (HANDOFF_SITES.size() < 8 && HANDOFF_SITES.add(cut > 0 ? site.substring(0, cut) : site)) {
            LOGGER.warn("a pause was needed while holding a lock that the running pause waits for (code that fires an event "
                    + "while holding a lock); ran it inside the running pause instead of waiting forever, from {}", site);
        }
    }

    /** Threads parked at a safepoint: they can't move before the stop ends, and a lock they hold stays held. */
    private static final java.util.Set<Long> PARKED = java.util.concurrent.ConcurrentHashMap.newKeySet();

    /**
     * Running participants that can't move before this stop ends: each waits for a lock (a monitor or a
     * java.util.concurrent lock) held by the stop owner, a thread waiting to stop the world, a thread parked at a
     * safepoint, or another thread counted here (a chain). Called while the stop waits for the others.
     */
    private static int blockedBehindStop(final Thread owner) {
        java.util.ArrayList<long[]> waiting = null; // {thread, lock owner}
        for (final Thread t : PARTICIPANTS) {
            if (t == owner || !working(t)) {
                continue;
            }
            final Thread.State s = t.getState();
            if (s != Thread.State.BLOCKED && s != Thread.State.WAITING && s != Thread.State.TIMED_WAITING) {
                continue;
            }
            final java.lang.management.ThreadInfo info = MX.getThreadInfo(t.threadId());
            if (info == null || info.getLockInfo() == null || info.getLockOwnerId() < 0
                    || info.getLockInfo().getIdentityHashCode() == System.identityHashCode(LOCK)) {
                continue; // not waiting for an owned lock, or re-entering LOCK to park
            }
            if (waiting == null) {
                waiting = new java.util.ArrayList<>();
            }
            waiting.add(new long[]{t.threadId(), info.getLockOwnerId()});
        }
        if (waiting == null) {
            return 0;
        }
        final java.util.HashSet<Long> stuck = new java.util.HashSet<>(REQUESTERS);
        stuck.addAll(PARKED);
        stuck.add(owner.threadId());
        int n = 0;
        for (boolean grew = true; grew; ) {
            grew = false;
            for (final java.util.Iterator<long[]> it = waiting.iterator(); it.hasNext(); ) {
                final long[] w = it.next();
                if (stuck.contains(w[1])) {
                    stuck.add(w[0]);
                    it.remove();
                    n++;
                    grew = true;
                }
            }
        }
        return n;
    }

    /** A participant other than {@code self} that still runs (not parked, not waiting): slow, not stuck. */
    private static boolean anyRunnable(final Thread self) {
        for (final Thread t : PARTICIPANTS) {
            if (t != self && working(t) && !PARKED.contains(t.threadId()) && t.getState() == Thread.State.RUNNABLE) {
                return true;
            }
        }
        return false;
    }

    /** A stop that waits this long (default 5 s) for the other islands logs what they are doing (at most once a minute). */
    static final long SLOW_STOP_NANOS = Long.getLong("difflux.slowStopMillis", 5000L) * 1_000_000L;
    public static long slowStops, stuckPauses;
    private static long lastSlowReport;

    private static void reportSlowStop(final Thread owner) {
        final long now = System.nanoTime();
        if (lastSlowReport != 0 && now - lastSlowReport < 60_000_000_000L) {
            return;
        }
        lastSlowReport = now;
        final StringBuilder sb = new StringBuilder();
        final Thread holder = stopOwner;
        for (final Thread t : PARTICIPANTS) {
            if (t == owner || (!working(t) && t != holder)) {
                continue;
            }
            final java.lang.management.ThreadInfo info = MX.getThreadInfo(t.threadId(), 24);
            if (info == null) {
                continue;
            }
            sb.append("\n  ").append(t.getName()).append(t == holder ? " (holds the pause) " : " ").append(info.getThreadState());
            if (info.getLockName() != null) {
                sb.append(" on ").append(info.getLockName());
                if (info.getLockOwnerName() != null) {
                    sb.append(" held by ").append(info.getLockOwnerName());
                }
            }
            for (final StackTraceElement e : info.getStackTrace()) {
                sb.append("\n      at ").append(e);
            }
        }
        LOGGER.warn("a pause requested by {} has waited {} ms for these threads (please report):{}", owner.getName(),
                SLOW_STOP_NANOS / 1_000_000L, sb);
    }

    private static boolean waitLock(final long millis) {
        try {
            LOCK.wait(millis);
            return false;
        } catch (final InterruptedException ignored) {
            return true;
        }
    }

    public static void stopTheWorldRun(final Runnable op) {
        stopTheWorld(() -> {
            op.run();
            return null;
        });
    }

    // ---------------------------------------------------------------- worker pool

    /**
     * Island workers, the tick thread (while it runs islands) and helpers hold a slot while they work, so together they
     * never use more hardware threads than this; helpers fill the slots of workers that are idle or waiting.
     */
    static final int SLOTS = Math.max(THREADS + 1, Cpu.THREADS - 1);
    private static final Semaphore CPU_SLOTS = new Semaphore(SLOTS);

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

        /** Estimated work of this level's islands (Diffract: shares the island phase's time between worlds). */
        public long work() {
            long w = 0L;
            for (final Island is : this.islands) {
                w += is.work;
            }
            return w;
        }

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
            PARTICIPANTS.add(self[0]);
            threads[i].start();
        }
    }

    private static void workerLoop(final IslandThread self, final Semaphore start) {
        while (true) {
            start.acquireUninterruptibly();
            runJob(self, job);
        }
    }

    private static void runJob(final IslandThread self, final Job j) {
        try {
            CPU_SLOTS.acquireUninterruptibly();
            try {
                enter();
                try {
                    runIslands(j, self);
                } finally {
                    leave();
                }
            } finally {
                CPU_SLOTS.release();
            }
        } finally {
            j.done.countDown();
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
                if (t != ABORTED) {
                    is.failure = t;
                    abort = CRASH_ON_FAILURE || abort; // else the other islands finish their tick
                }
            } finally {
                resetThreadState(self);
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
                if (SPLIT_SPAWN && net.minecraft.world.level.NaturalSpawner.diffractCanSplit(level)) {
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
        is.stage = 1; // vanilla clears handlingTick here; entities started from now on tick next tick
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
        is.stage = 2; // block-entity tickers added from now on tick next tick, as in vanilla's loop
        if (ctx.tickBlockEntities) {
            final boolean runs = ctx.trm.runsNormally();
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
     * Helper threads for parallel phases inside one island (checkerboard): items are grouped into sub-areas coloured
     * in a 2x2 pattern; sub-areas of one colour are one sub-area apart and tick in parallel, the four colours one after
     * another, items inside a sub-area in the island's order. Random ticks use 2x2-chunk sub-areas, entities and block
     * entities 4x4-chunk ones. What a sub-area may touch around itself is in {@link Reach}.
     */
    public static final int HELPERS = ENABLED ? Math.max(0, Integer.getInteger("difflux.helperThreads", THREADS)) : 0;
    static final int CHECKER_MIN_CHUNKS = Integer.getInteger("difflux.checkerMinChunks", 64);
    static final boolean SPLIT_SPAWN = Boolean.parseBoolean(System.getProperty("diffract.splitSpawn", "true")); // Diffract
    /** Checkerboard colour passes (island threads count concurrently). */
    static final java.util.concurrent.atomic.LongAdder CHECKER_PHASES = new java.util.concurrent.atomic.LongAdder();

    @FunctionalInterface
    interface ChunkBody {
        void run(LevelChunk chunk);
    }

    static final int CHECKER_MIN_ENTITIES = Integer.getInteger("difflux.checkerMinEntities", 256);
    static final int CHECKER_MIN_BLOCK_ENTITIES = Integer.getInteger("difflux.checkerMinBlockEntities", 512);
    /** Entity and block-entity sub-areas are 2^6 = 64 blocks (4x4 chunks); reach limits in {@link Reach}. */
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
                        if (this.failure == null || this.failure == ABORTED) {
                            this.failure = t;
                        }
                    }
                    if (t != ABORTED && this.island != null && CRASH_ON_FAILURE) {
                        abort = true;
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
                PARTICIPANTS.add(self[0]);
                self[0].start();
            }
            helpersStarted = true;
        }
    }

    private static void helperLoop(final IslandThread self) {
        while (true) {
            try {
                helpWith(self, helperQueue.take());
            } catch (final InterruptedException ignored) {
                // keep serving
            }
        }
    }

    private static void helpWith(final IslandThread self, final SubPhase<?> sp) {
        if (sp.next.get() >= sp.cells.size()) {
            return; // the caller already took every item: don't wake up for nothing
        }
        self.island = sp.island;
        CPU_SLOTS.acquireUninterruptibly();
        try {
            enter();
            try {
                sp.work();
            } finally {
                leave();
                resetThreadState(self);
                self.island = null;
            }
        } finally {
            CPU_SLOTS.release();
        }
    }

    /** Per-thread scratch state back to its defaults after a unit of island work (also after an exception). */
    private static void resetThreadState(final IslandThread self) {
        if (stickyOwner == Thread.currentThread()) {
            releaseSticky();
        }
        if (self != null) {
            self.resetState();
        } else {
            IslandRandom.resetMainOverride();
            mainSubShift = -1;
        }
    }

    /** @deprecated replaced by {@link Reach#mustStopMove}; kept so every patch of the series still compiles. */
    @Deprecated
    public static boolean farMove(final double fromX, final double fromZ, final double toX, final double toZ) {
        return Math.abs(toX - fromX) > Reach.SHORT_MOVE || Math.abs(toZ - fromZ) > Reach.SHORT_MOVE;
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
        boolean interrupted = false;
        synchronized (sp) {
            while (sp.done < ranges.size()) {
                interrupted |= waitOn(sp);
            }
        }
        reinterrupt(interrupted);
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
        if (stickyOwner == Thread.currentThread()) {
            releaseSticky(); // helpers can't start while this thread holds a pause
        }
        final int chunks = Math.max(1, Math.min(HELPERS + 1, (n + grain - 1) / Math.max(1, grain)));
        if (chunks <= 1 || HELPERS == 0) {
            body.run(0, n);
            return;
        }
        // several threads inside one island: use the island's synchronized paths, as in a checkerboard
        final boolean wasChecker = is.checker;
        is.checker = true;
        try {
            flatForParallel(is, n, chunks, body);
        } finally {
            is.checker = wasChecker;
        }
        is.runPendingNavigation();
    }

    private static void flatForParallel(final Island is, final int n, final int chunks, final diffluence.Workers.RangeBody body) {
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
        boolean interrupted = false;
        synchronized (sp) {
            while (sp.done < ranges.size()) {
                interrupted |= waitOn(sp);
            }
        }
        enter();
        reinterrupt(interrupted);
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
        if (stickyOwner == Thread.currentThread()) {
            releaseSticky(); // helpers can't start while this thread holds a pause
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
                // wait for helpers without counting as running (a stop can proceed) and without a CPU slot (helpers take it)
                leave();
                CPU_SLOTS.release();
                boolean interrupted = false;
                synchronized (sp) {
                    while (sp.done < cells.size()) {
                        interrupted |= waitOn(sp);
                    }
                }
                CPU_SLOTS.acquireUninterruptibly();
                enter();
                reinterrupt(interrupted);
                // between colours only this thread runs the island: deferred path work runs as island code
                is.checker = false;
                try {
                    is.runPendingNavigation();
                } finally {
                    is.checker = true;
                }
                CHECKER_PHASES.increment();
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
        final long key = cellKey(chunkX >> CELL_SHIFT, chunkZ >> CELL_SHIFT);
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
        if (c == null || c.removed) {
            final int x = chunk.getPos().x(), z = chunk.getPos().z();
            final long key = cellKey(x >> CELL_SHIFT, z >> CELL_SHIFT);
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
        final long key = cellKey(cx >> CELL_SHIFT, cz >> CELL_SHIFT);
        Cell c = e.diffluxCell;
        if (c == null || c.removed || c.key != key || c.level != level) {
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

    // ---------------------------------------------------------------- single-threaded fallback

    /**
     * {@code -Ddifflux.onFailure=crash}: an exception in island code crashes the server, as on Paper. By default it is
     * logged, the failed island's remaining scheduled ticks run next tick, and the server ticks single-threaded until
     * restart.
     */
    static final boolean CRASH_ON_FAILURE = "crash".equalsIgnoreCase(System.getProperty("difflux.onFailure"));
    /** {@code -Ddifflux.autoFallback=false}: no single-threaded spells after pause handoffs or pause-heavy ticks (tests). */
    static final boolean AUTO_FALLBACK = !"false".equalsIgnoreCase(System.getProperty("difflux.autoFallback"));
    private static volatile boolean fallbackForever, fallbackTimed;
    private static volatile long fallbackDeadline;
    private static volatile String fallbackReason;
    private static volatile long fallbackSince;
    public static long fallbacks;
    /** Worlds whose island failed: they tick single-threaded until restart, the others keep their islands (tick thread only). */
    private static final java.util.Map<ServerLevel, String> FAILED_WORLDS = new java.util.WeakHashMap<>();
    private static long lastReminder;

    /** Tick single-threaded for {@code seconds} (negative: until restart), logged with the reason. */
    public static void fallback(final String reason, final long seconds) {
        if (seconds < 0) {
            fallbackForever = true;
        } else {
            if (fallbackForever || (fallbackTimed && fallbackDeadline - System.nanoTime() > seconds * 1_000_000_000L)) {
                return; // a longer spell is already running
            }
            fallbackDeadline = System.nanoTime() + seconds * 1_000_000_000L;
            fallbackTimed = true;
        }
        fallbackReason = reason;
        fallbackSince = System.currentTimeMillis();
        lastReminder = System.nanoTime();
        fallbacks++;
        LOGGER.warn("ticking single-threaded {}: {}", seconds < 0 ? "until restart" : "for " + seconds + " s", reason);
    }

    /** One world ticks single-threaded until restart (its island failed); the other worlds keep ticking on several cores. */
    static void worldFallback(final ServerLevel level, final String reason) {
        FAILED_WORLDS.put(level, clock(System.currentTimeMillis()) + ": " + reason);
        lastReminder = System.nanoTime();
        fallbacks++;
        LOGGER.warn("world {} ticks single-threaded until restart, the other worlds keep their islands: {}",
                level.getWorld().getName(), reason);
    }

    private static String clock(final long millis) {
        return java.time.LocalTime.ofInstant(java.time.Instant.ofEpochMilli(millis), java.time.ZoneId.systemDefault())
                .truncatedTo(java.time.temporal.ChronoUnit.MINUTES).toString();
    }

    /** What ticks single-threaded and why, or null when nothing does (for /difflux and the reminders). */
    public static String fallbackStatus() {
        final StringBuilder sb = new StringBuilder();
        if (fallbackForever) {
            sb.append("Ticking single-threaded until restart (since ").append(clock(fallbackSince)).append("): ").append(fallbackReason);
        } else if (fallbackTimed && System.nanoTime() - fallbackDeadline < 0) {
            sb.append("Ticking single-threaded for ").append((fallbackDeadline - System.nanoTime()) / 1_000_000_000L)
                    .append(" more s (since ").append(clock(fallbackSince)).append("): ").append(fallbackReason);
        }
        for (final java.util.Map.Entry<ServerLevel, String> e : FAILED_WORLDS.entrySet()) {
            if (sb.length() > 0) {
                sb.append('\n');
            }
            sb.append("World ").append(e.getKey().getWorld().getName()).append(" ticks single-threaded until restart (since ").append(e.getValue()).append(')');
        }
        return sb.length() == 0 ? null : sb.toString();
    }

    /** Every 5 minutes while something ticks single-threaded until restart: say so, so it isn't missed for days. */
    private static void remindFallback() {
        final long now = System.nanoTime();
        if (now - lastReminder < 300_000_000_000L || !(fallbackForever || !FAILED_WORLDS.isEmpty())) {
            return;
        }
        lastReminder = now;
        LOGGER.warn("{}. Multicore ticking comes back after a restart; /difflux shows the counters.", fallbackStatus());
    }

    public static boolean inFallback() {
        if (fallbackForever) {
            return true;
        }
        if (fallbackTimed) {
            if (System.nanoTime() - fallbackDeadline < 0) {
                return true;
            }
            fallbackTimed = false;
            LOGGER.info("multicore ticking again after a single-threaded spell ({})", fallbackReason);
        }
        return false;
    }

    // per-phase averages for /difflux (tick thread only)
    private static double avgPhaseNanos, avgPausedNanos;
    private static long stwAtPhaseStart;
    private static int pauseHeavyPhases;

    private static void phaseDone(final long phase) {
        final long paused = Math.min(phase, stwNanos - stwAtPhaseStart);
        avgPhaseNanos += (phase - avgPhaseNanos) * 0.05;
        avgPausedNanos += (paused - avgPausedNanos) * 0.05;
        // pauses took most of the multicore part for a while: one thread does the same work without the pauses
        pauseHeavyPhases = phase > 2_000_000L && paused > phase * 0.85 ? pauseHeavyPhases + 1 : 0;
        if (pauseHeavyPhases >= 600 && AUTO_FALLBACK) {
            pauseHeavyPhases = 0;
            fallback("pauses took more than 85% of the multicore part of the tick for 600 ticks", 600);
        }
    }

    /** Tick time, multicore part and paused part (averages), and the single-threaded spell, for /difflux. */
    static String tickSummary() {
        final double tick = net.minecraft.server.MinecraftServer.getServer().getAverageTickTimeNanos();
        final double multi = Math.max(0.0, avgPhaseNanos - avgPausedNanos);
        return String.format(java.util.Locale.ROOT, " tickMs=%.1f multicoreMs=%.1f pausedMs=%.1f singleThreaded=%.0f%%", tick / 1e6,
                multi / 1e6, avgPausedNanos / 1e6, tick > 0 ? Math.min(100.0, Math.max(0.0, 100.0 * (tick - multi) / tick)) : 100.0)
                + " singleThreadedNow=" + (inFallback() ? "all" : FAILED_WORLDS.isEmpty() ? "no" : FAILED_WORLDS.size() + "worlds") + " fallbacks=" + fallbacks;
    }

    /** Island mode is used unless the level had fewer than two islands recently, or redstone is not vanilla. */
    public static boolean wantIslandMode(final ServerLevel level) {
        if (!ENABLED || THREADS < 1) {
            return false;
        }
        remindFallback();
        if (inFallback() || (!FAILED_WORLDS.isEmpty() && FAILED_WORLDS.containsKey(level))) {
            serialPhases++;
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
            if (t == null || t.isRemoved()) { // Paper's loop drops nulls too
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
                    final Cell o = level.diffluxCells.get(cellKey(cl.x + dx, cl.z + dz));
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
            final Island is = islands.get(islandOfCell[idx[n++]]);
            is.blockEvents.add(ev.get(i));
            is.work += 1;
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
        if (nSp > 0 && islands.size() > 1) {
            markSharedPlayers(level);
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
        active.clear();
        lastCell = null;
        lastLevel = null;
        if ((level.diffluxStamp & (PRUNE_INTERVAL - 1)) == 0) {
            pruneCells(level);
        }
        return prepared;
    }

    /**
     * A spawned mob counts for every player within that player's tick view distance (or 8 chunks without per-player
     * caps). Islands that share such a player spawn under the level's lock ({@link #spawnLocked}). The margin covers
     * the spread of a spawn pack and players that moved since the player map was updated.
     */
    private static void markSharedPlayers(final ServerLevel level) {
        final int margin = 3;
        for (final net.minecraft.server.level.ServerPlayer player : level.players()) {
            final int r = Math.max(8, ca.spottedleaf.moonrise.common.PlatformHooks.get().getTickViewDistance(player)) + margin;
            final int cx = player.getBlockX() >> 4, cz = player.getBlockZ() >> 4;
            Island first = null;
            for (int x = (cx - r) >> CELL_SHIFT, x1 = (cx + r) >> CELL_SHIFT; x <= x1; ++x) {
                for (int z = (cz - r) >> CELL_SHIFT, z1 = (cz + r) >> CELL_SHIFT; z <= z1; ++z) {
                    final Cell c = level.diffluxCells.get(cellKey(x, z));
                    if (c == null || c.stamp != level.diffluxStamp || c.island == null || c.island == first || c.island.spawnChunks.isEmpty()) {
                        continue;
                    }
                    if (first == null) {
                        first = c.island;
                    } else {
                        first.sharesPlayers = true;
                        c.island.sharesPlayers = true;
                    }
                }
            }
        }
    }

    /** Cells unused for this many prepares are dropped from the grid (it would otherwise grow with every area visited). */
    static final int PRUNE_INTERVAL = 1024;

    private static void pruneCells(final ServerLevel level) {
        final int stamp = level.diffluxStamp;
        final var it = level.diffluxCells.values().iterator();
        while (it.hasNext()) {
            final Cell c = it.next();
            if (stamp - c.stamp > PRUNE_INTERVAL) {
                c.removed = true; // chunk and entity caches look the cell up again
                it.remove();
            }
        }
    }

    /** Runs the islands of every prepared level together (one parallel phase across worlds). */
    public static void runPrepared(final List<Prepared> levels) {
        final long r0 = System.nanoTime();
        stwAtPhaseStart = stwNanos;
        final ArrayList<Island> all = new ArrayList<>();
        for (final Prepared p : levels) {
            for (final Island is : p.islands) {
                if (is.work > 0) { // a level with nothing to tick only has an empty placeholder island
                    all.add(is);
                }
            }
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
        PARTICIPANTS.add(mainThread);
        abort = false;
        final int workers = Math.max(0, Math.min(THREADS, sorted.length - 1)); // no island may have work at all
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
            CPU_SLOTS.acquireUninterruptibly();
            try {
                enter();
                try {
                    runIslands(j, null);
                } finally {
                    leave();
                }
            } finally {
                CPU_SLOTS.release();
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
            if (stickyOwner != null) {
                synchronized (LOCK) { // a pause kept past its owner's last unit of work ends with the phase
                    stickyOwner = null;
                    stopRequested = false;
                    stopOwner = null;
                    stwCount++;
                    LOCK.notifyAll();
                }
            }
            PARALLEL = false;
            job = null;
            abort = false; // a failure is thrown by finish()
        }
        lastJointIslands = sorted.length; // islands with work
        if (sorted.length >= 2) {
            parallelPhases++;
            islandSum += sorted.length;
        }
        maxIslands = Math.max(maxIslands, sorted.length);
        final long phase = System.nanoTime() - r0;
        phaseNanos += phase;
        phaseDone(phase);
        replay(levels);
    }

    /**
     * Replays the deferred bookkeeping of every level in the order it happened, before any level goes on with its tick.
     * One list for all levels: an entity that walks through a portal is added to the other world by this world's island,
     * and that world's own island may remove it in the same phase (despawn). Level by level, the removal ran before the add
     * and left a removed entity in the tracker, which crashed the next tick.
     */
    private static void replay(final List<Prepared> levels) {
        final ArrayList<Deferred> all = new ArrayList<>();
        for (final Prepared p : levels) {
            // the cell grid outlives the tick: without this a cell kept the island (and every mob in it) of the last tick it
            // was active in, so memory grew while players explored
            for (final Cell c : p.cells) {
                c.island = null;
            }
            for (final Island is : p.islands) {
                all.addAll(is.deferred);
            }
        }
        all.sort((a, b) -> Long.compare(a.seq(), b.seq()));
        for (int i = 0; i < all.size(); ++i) {
            final Deferred d = all.get(i);
            try {
                d.task().run();
            } catch (final Throwable t) {
                if (d.island().replayFailure == null) {
                    d.island().replayFailure = t;
                }
            }
        }
        deferred += all.size();
    }

    /** After {@link #runPrepared}: the level's block events and block entity lists; rethrows failures. */
    public static void finish(final Prepared p) {
        final ServerLevel level = p.level;
        final ArrayList<Island> islands = p.islands;
        Throwable failure = null;
        final ArrayList<BlockEventData> requeue = new ArrayList<>();
        try {
            for (final Island is : islands) {
                requeue.addAll(is.rescheduleEvents);
                requeue.addAll(is.blockEvents); // queued after the island's block-event phase: next tick, as in vanilla
                if (failure == null && is.failure != null) {
                    failure = is.failure;
                }
            }
            for (final Island is : islands) {
                if (failure == null && is.replayFailure != null) {
                    failure = is.replayFailure;
                }
            }
        } finally {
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
        }
        int working = 0;
        Island lone = null;
        for (final Island is : islands) {
            if (is.work > 0) {
                working++;
                lone = is;
            }
        }
        level.diffluxLastIslands = working;
        // fewer than two islands: the serial Paper path is cheaper, unless the lone island is busy enough to split
        if (working < 2 && lastJointIslands < 2 && (lone == null || !wouldSplit(lone))) {
            level.diffluxIslandRecheck = RECHECK_TICKS;
            serialPhases++;
        }
        if (failure != null && !CRASH_ON_FAILURE && !(failure instanceof VirtualMachineError && !(failure instanceof StackOverflowError))) {
            // the failed island's scheduled ticks that didn't run yet run next tick; everything else in it ticks next tick anyway
            for (final Island is : islands) {
                if (is.failure != null) {
                    for (final ScheduledTick<?> st : is.blockTickSet) {
                        @SuppressWarnings("unchecked") final ScheduledTick<Block> b = (ScheduledTick<Block>) st;
                        level.diffluxBlockTicks().schedule(b);
                    }
                    for (final ScheduledTick<?> st : is.fluidTickSet) {
                        @SuppressWarnings("unchecked") final ScheduledTick<Fluid> f = (ScheduledTick<Fluid>) st;
                        level.diffluxFluidTicks().schedule(f);
                    }
                }
            }
            LOGGER.error("Exception in island tick; this world goes on single-threaded (-Ddifflux.onFailure=crash stops the server as Paper does)", failure);
            worldFallback(level, "an island failed: " + failure);
            return;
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

    private static boolean wouldSplit(final Island is) {
        return HELPERS > 0 && (is.spawnChunks.size() + is.randomChunks.size() >= CHECKER_MIN_CHUNKS
                || is.entities.size() >= CHECKER_MIN_ENTITIES || is.tickers.size() >= CHECKER_MIN_BLOCK_ENTITIES);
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
                + " phaseMs=" + String.format("%.1f", phaseNanos / 1e6) + " checkerPhases=" + CHECKER_PHASES.sum() + " helpers=" + HELPERS
                + " slots=" + SLOTS + " cores=" + Cpu.CORES + " avgStopUs=" + avgStopNanos / 1000 + " slowStops=" + slowStops + " stuckPauses=" + stuckPauses + " handoffs=" + handoffs + " escapes=" + escapes + " reparks=" + reparks + " keptPauses=" + keptPauses + " escalations=" + escalations
                + tickSummary() + PluginSafety.pluginLockSummary() + PluginSafety.slowCallSummary() + PluginSafety.pauseSummary() + " " + Reach.summary();
    }
}
