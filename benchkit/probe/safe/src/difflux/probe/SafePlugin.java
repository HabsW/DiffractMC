package difflux.probe;

import io.papermc.paper.event.entity.EntityMoveEvent;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.locks.ReentrantLock;
import org.bukkit.Bukkit;
import org.bukkit.event.EventHandler;
import org.bukkit.event.Listener;
import org.bukkit.plugin.java.JavaPlugin;

/**
 * Island-safe: runs on island threads. Fires an event that a normal plugin listens to (which stops the world on
 * Difflux) while holding a lock, in three ways: a monitor, a ReentrantLock, and a chain (another island holds a second
 * lock while it waits for the first, a third island waits for that second lock).
 */
public final class SafePlugin extends JavaPlugin implements Listener {
    public static final Object SHARED = new Object();
    public static final ReentrantLock SHARED_LOCK = new ReentrantLock();
    public static final ReentrantLock CHAIN_A = new ReentrantLock(), CHAIN_B = new ReentrantLock();
    public static final AtomicLong UNDER_LOCK = new AtomicLong(), UNDER_JUC = new AtomicLong(), CHAIN = new AtomicLong(), CONTENDED = new AtomicLong();

    /** Holds the lock a moment before stopping the world, so other islands really wait for it. */
    private static void hold() {
        final long end = System.nanoTime() + 30_000L;
        while (System.nanoTime() < end) {
            Thread.onSpinWait();
        }
    }

    private static void lock(final ReentrantLock l) {
        if (!l.tryLock()) {
            CONTENDED.incrementAndGet();
            l.lock();
        }
    }

    @Override
    public void onEnable() {
        Bukkit.getPluginManager().registerEvents(this, this);
    }

    @EventHandler
    public void move(final EntityMoveEvent e) {
        final int k = (e.getEntity().getEntityId() + Bukkit.getCurrentTick()) & 31;
        switch (k) {
            case 0, 1, 2, 3 -> {
                synchronized (SHARED) {
                    UNDER_LOCK.incrementAndGet();
                    Bukkit.getPluginManager().callEvent(new ProbeEvent()); // stops the world on Difflux while SHARED is held
                }
            }
            case 4, 5 -> {
                lock(SHARED_LOCK);
                try {
                    UNDER_JUC.incrementAndGet();
                    hold();
                    Bukkit.getPluginManager().callEvent(new ProbeEvent());
                } finally {
                    SHARED_LOCK.unlock();
                }
            }
            case 6 -> {
                lock(CHAIN_A); // the requester: holds A while it stops the world
                try {
                    CHAIN.incrementAndGet();
                    hold();
                    Bukkit.getPluginManager().callEvent(new ProbeEvent());
                } finally {
                    CHAIN_A.unlock();
                }
            }
            case 7, 8 -> {
                lock(CHAIN_B); // holds B, then waits for A
                try {
                    hold();
                    lock(CHAIN_A);
                    CHAIN_A.unlock();
                } finally {
                    CHAIN_B.unlock();
                }
            }
            case 9, 10 -> {
                lock(CHAIN_B); // waits for B
                CHAIN_B.unlock();
            }
            default -> {
            }
        }
    }
}
