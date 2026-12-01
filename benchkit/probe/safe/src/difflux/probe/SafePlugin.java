package difflux.probe;

import io.papermc.paper.event.entity.EntityMoveEvent;
import java.util.concurrent.atomic.AtomicLong;
import org.bukkit.Bukkit;
import org.bukkit.event.EventHandler;
import org.bukkit.event.Listener;
import org.bukkit.plugin.java.JavaPlugin;

/** Island-safe: runs on island threads. Holds a shared lock while firing an event that a normal plugin listens to. */
public final class SafePlugin extends JavaPlugin implements Listener {
    public static final Object SHARED = new Object();
    public static final AtomicLong UNDER_LOCK = new AtomicLong();

    @Override
    public void onEnable() {
        Bukkit.getPluginManager().registerEvents(this, this);
    }

    @EventHandler
    public void move(final EntityMoveEvent e) {
        if ((e.getEntity().getEntityId() + Bukkit.getCurrentTick()) % 8 != 0) {
            return;
        }
        synchronized (SHARED) {
            UNDER_LOCK.incrementAndGet();
            Bukkit.getPluginManager().callEvent(new ProbeEvent()); // stops the world on Difflux while SHARED is held
        }
    }
}
