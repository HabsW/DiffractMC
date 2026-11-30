package diffluence;

import java.util.concurrent.ForkJoinPool;
import java.util.concurrent.ForkJoinWorkerThread;
import java.util.concurrent.RecursiveAction;

/**
 * Shared worker pool for exact fork-join phases: the tick thread forks pure, read-only work over an index range,
 * participates in it, and waits; results are then applied serially in vanilla order by the caller.
 *
 * <p>Size: {@code -Ddiffluence.workers=N} (default {@code min(8, availableProcessors/2)}); {@code 0} or {@code 1}
 * disables parallel phases entirely (every caller then runs its vanilla serial loop).
 */
public final class Workers {
    private Workers() {
    }

    public static final int PARALLELISM = DiffluenceConfig.DISABLE_ALL ? 0
            : Integer.getInteger("diffluence.workers", Math.max(1, Math.min(8, Runtime.getRuntime().availableProcessors() / 2)));

    private static volatile ForkJoinPool pool;

    public static boolean available() {
        return PARALLELISM > 1;
    }

    private static ForkJoinPool pool() {
        ForkJoinPool p = pool;
        if (p == null) {
            synchronized (Workers.class) {
                p = pool;
                if (p == null) {
                    final java.util.concurrent.atomic.AtomicInteger ids = new java.util.concurrent.atomic.AtomicInteger();
                    p = new ForkJoinPool(PARALLELISM, fjp -> {
                        final ForkJoinWorkerThread t = ForkJoinPool.defaultForkJoinWorkerThreadFactory.newThread(fjp);
                        t.setName("Diffluence Worker #" + ids.incrementAndGet());
                        t.setDaemon(true);
                        return t;
                    }, null, false);
                    pool = p;
                }
            }
        }
        return p;
    }

    @FunctionalInterface
    public interface RangeBody {
        void run(int from, int to);
    }

    /**
     * Runs {@code body} over [0, n) split into chunks of at least {@code grain}; blocks until all chunks are done.
     * Exceptions are rethrown on the calling thread (callers fall back to their serial vanilla path).
     */
    public static void parallelFor(final int n, final int grain, final RangeBody body) {
        final int chunks = Math.max(1, Math.min(PARALLELISM, (n + grain - 1) / Math.max(1, grain)));
        if (chunks <= 1) {
            body.run(0, n);
            return;
        }
        pool().invoke(new Range(body, 0, n, (n + chunks - 1) / chunks));
    }

    private static final class Range extends RecursiveAction {
        final RangeBody body;
        final int from, to, step;

        Range(final RangeBody body, final int from, final int to, final int step) {
            this.body = body;
            this.from = from;
            this.to = to;
            this.step = step;
        }

        @Override
        protected void compute() {
            if (this.to - this.from <= this.step) {
                this.body.run(this.from, this.to);
                return;
            }
            final int mid = this.from + this.step;
            invokeAll(new Range(this.body, this.from, mid, this.step), new Range(this.body, mid, this.to, this.step));
        }
    }
}
