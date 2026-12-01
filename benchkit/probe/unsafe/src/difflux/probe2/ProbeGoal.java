package difflux.probe2;

import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import net.minecraft.world.entity.ai.goal.Goal;

/** An NMS goal from a normal plugin: records how many threads run probe goals at the same time. */
public final class ProbeGoal extends Goal {
    static final AtomicInteger ACTIVE = new AtomicInteger();
    static final AtomicInteger MAX = new AtomicInteger();
    static final AtomicLong CALLS = new AtomicLong();

    @Override
    public boolean canUse() {
        return true;
    }

    @Override
    public boolean requiresUpdateEveryTick() {
        return true;
    }

    @Override
    public void tick() {
        final int now = ACTIVE.incrementAndGet();
        MAX.accumulateAndGet(now, Math::max);
        CALLS.incrementAndGet();
        final long end = System.nanoTime() + 20_000L; // long enough for two islands to overlap
        while (System.nanoTime() < end) {
            Thread.onSpinWait();
        }
        ACTIVE.decrementAndGet();
    }
}
