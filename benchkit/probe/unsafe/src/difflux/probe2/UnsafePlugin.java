package difflux.probe2;

import difflux.probe.ProbeEvent;
import difflux.probe.SafePlugin;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Collections;
import java.util.Set;
import java.util.WeakHashMap;
import java.util.concurrent.atomic.AtomicLong;
import org.bukkit.Bukkit;
import org.bukkit.World;
import org.bukkit.entity.Mob;
import org.bukkit.event.EventHandler;
import org.bukkit.event.Listener;
import org.bukkit.event.player.PlayerStatisticIncrementEvent;
import org.bukkit.plugin.java.JavaPlugin;

public final class UnsafePlugin extends JavaPlugin implements Listener {
    private final AtomicLong probe = new AtomicLong(), stats = new AtomicLong();
    private final Set<Object> withGoal = Collections.newSetFromMap(new WeakHashMap<>());

    @Override
    public void onEnable() {
        Bukkit.getPluginManager().registerEvents(this, this);
        Bukkit.getScheduler().runTaskTimer(this, () -> {
            for (final World w : Bukkit.getWorlds()) {
                for (final Mob m : w.getEntitiesByClass(Mob.class)) {
                    final net.minecraft.world.entity.Mob h = ((org.bukkit.craftbukkit.entity.CraftMob) m).getHandle();
                    if (this.withGoal.add(h)) {
                        goals(h).addGoal(0, new ProbeGoal());
                    }
                }
            }
        }, 100L, 100L);
    }

    private static java.lang.reflect.Field goalField;

    /** Mob.goalSelector is protected: plugins reach it by reflection, as custom-mob plugins do. */
    private static net.minecraft.world.entity.ai.goal.GoalSelector goals(final net.minecraft.world.entity.Mob h) {
        try {
            if (goalField == null) {
                goalField = net.minecraft.world.entity.Mob.class.getDeclaredField("goalSelector");
                goalField.setAccessible(true);
            }
            return (net.minecraft.world.entity.ai.goal.GoalSelector) goalField.get(h);
        } catch (final ReflectiveOperationException e) {
            throw new IllegalStateException(e);
        }
    }

    @EventHandler
    public void probe(final ProbeEvent e) {
        this.probe.incrementAndGet();
    }

    @EventHandler
    public void stat(final PlayerStatisticIncrementEvent e) {
        this.stats.incrementAndGet();
    }

    @Override
    public void onDisable() {
        final String out = System.getProperty("probe.out");
        if (out == null) return;
        try {
            Files.writeString(Path.of(out), "probeEvents\t" + this.probe.get() + "\nunderLock\t" + SafePlugin.UNDER_LOCK.get() + "\nunderJucLock\t" + SafePlugin.UNDER_JUC.get() + "\nchainRequests\t" + SafePlugin.CHAIN.get() + "\ncontended\t" + SafePlugin.CONTENDED.get()
                    + "\nstatEvents\t" + this.stats.get() + "\ngoalCalls\t" + ProbeGoal.CALLS.get() + "\ngoalMaxConcurrent\t" + ProbeGoal.MAX.get()
                    + "\nmobsWithGoal\t" + this.withGoal.size() + "\n");
        } catch (final Exception ex) {
            this.getLogger().warning("probe: " + ex);
        }
    }
}
