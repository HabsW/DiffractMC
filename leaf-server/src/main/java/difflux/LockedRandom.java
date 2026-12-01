package difflux;

import net.minecraft.util.RandomSource;
import net.minecraft.world.level.levelgen.PositionalRandomFactory;

/**
 * A random shared by several islands (loot-table random sequences): every call holds the shared random's monitor, so
 * concurrent draws can't corrupt its state. The order of draws between islands is the order they happen in.
 */
public final class LockedRandom implements RandomSource {
    private final RandomSource shared;

    public LockedRandom(final RandomSource shared) {
        this.shared = shared;
    }

    @Override
    public RandomSource fork() {
        synchronized (this.shared) {
            return this.shared.fork();
        }
    }

    @Override
    public PositionalRandomFactory forkPositional() {
        synchronized (this.shared) {
            return this.shared.forkPositional();
        }
    }

    @Override
    public void setSeed(final long seed) {
        synchronized (this.shared) {
            this.shared.setSeed(seed);
        }
    }

    @Override
    public int nextInt() {
        synchronized (this.shared) {
            return this.shared.nextInt();
        }
    }

    @Override
    public int nextInt(final int bound) {
        synchronized (this.shared) {
            return this.shared.nextInt(bound);
        }
    }

    @Override
    public long nextLong() {
        synchronized (this.shared) {
            return this.shared.nextLong();
        }
    }

    @Override
    public boolean nextBoolean() {
        synchronized (this.shared) {
            return this.shared.nextBoolean();
        }
    }

    @Override
    public float nextFloat() {
        synchronized (this.shared) {
            return this.shared.nextFloat();
        }
    }

    @Override
    public double nextDouble() {
        synchronized (this.shared) {
            return this.shared.nextDouble();
        }
    }

    @Override
    public double nextGaussian() {
        synchronized (this.shared) {
            return this.shared.nextGaussian();
        }
    }
}
