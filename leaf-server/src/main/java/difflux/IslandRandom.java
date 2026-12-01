package difflux;

import net.minecraft.util.RandomSource;
import net.minecraft.world.level.levelgen.PositionalRandomFactory;

/**
 * The level random ({@code Level.random}). On the tick thread and every non-island thread it is the level's own
 * random, as in Paper; on an island thread it is that thread's random, so islands never race on one seed.
 */
public final class IslandRandom implements RandomSource {
    private final RandomSource base;
    private final boolean entityShared;

    public IslandRandom(final RandomSource base) {
        this(base, false);
    }

    /**
     * @param entityShared true for Paper's {@code Entity.SHARED_RANDOM}: on island threads {@code setSeed} is ignored,
     *                     as Paper ignores it on the shared random after the first call.
     */
    public IslandRandom(final RandomSource base, final boolean entityShared) {
        this.base = base;
        this.entityShared = entityShared;
    }

    /** Diffract: spawn dry pass/replay on the tick thread (which is not an IslandThread) use this source. */
    static RandomSource mainOverride;
    static Thread mainOverrideThread;

    private RandomSource cur() {
        if (Thread.currentThread() instanceof IslandThread t) {
            final RandomSource o = t.randomOverride;
            return o != null ? o : t.random;
        }
        final RandomSource o = mainOverride;
        return o != null && Thread.currentThread() == mainOverrideThread ? o : this.base;
    }

    /** Runs with {@code seed} as the thread's level random until {@link #endOverride()}. */
    public static void beginOverride(final long seed) {
        if (Thread.currentThread() instanceof IslandThread t) {
            t.spawnRandom.setSeed(seed);
            t.randomOverride = t.spawnRandom;
        } else if (ca.spottedleaf.moonrise.common.util.TickThread.isTickThread()) {
            if (mainSpawnRandom == null) mainSpawnRandom = new ca.spottedleaf.moonrise.common.util.ThreadUnsafeRandom(0L);
            mainSpawnRandom.setSeed(seed);
            mainOverrideThread = Thread.currentThread();
            mainOverride = mainSpawnRandom;
        }
    }

    public static void endOverride() {
        if (Thread.currentThread() instanceof IslandThread t) {
            t.randomOverride = null;
        } else if (Thread.currentThread() == mainOverrideThread) {
            mainOverride = null;
        }
    }

    /** Clears an override the tick thread left behind (an exception between begin and end). */
    static void resetMainOverride() {
        if (Thread.currentThread() == mainOverrideThread) {
            mainOverride = null;
        }
    }

    private static ca.spottedleaf.moonrise.common.util.ThreadUnsafeRandom mainSpawnRandom;

    @Override
    public RandomSource fork() {
        return this.cur().fork();
    }

    @Override
    public PositionalRandomFactory forkPositional() {
        return this.cur().forkPositional();
    }

    @Override
    public void setSeed(final long seed) {
        if (this.entityShared && Thread.currentThread() instanceof IslandThread) {
            return;
        }
        this.cur().setSeed(seed);
    }

    @Override
    public int nextInt() {
        return this.cur().nextInt();
    }

    @Override
    public int nextInt(final int bound) {
        return this.cur().nextInt(bound);
    }

    @Override
    public int nextIntBetweenInclusive(final int min, final int maxInclusive) {
        return this.cur().nextIntBetweenInclusive(min, maxInclusive);
    }

    @Override
    public int nextInt(final int origin, final int bound) {
        return this.cur().nextInt(origin, bound);
    }

    @Override
    public long nextLong() {
        return this.cur().nextLong();
    }

    @Override
    public boolean nextBoolean() {
        return this.cur().nextBoolean();
    }

    @Override
    public float nextFloat() {
        return this.cur().nextFloat();
    }

    @Override
    public double nextDouble() {
        return this.cur().nextDouble();
    }

    @Override
    public double nextGaussian() {
        return this.cur().nextGaussian();
    }

    @Override
    public double triangle(final double mean, final double spread) {
        return this.cur().triangle(mean, spread);
    }

    @Override
    public float triangle(final float mean, final float spread) {
        return this.cur().triangle(mean, spread);
    }

    @Override
    public void consumeCount(final int rounds) {
        this.cur().consumeCount(rounds);
    }
}
