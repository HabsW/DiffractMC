package difflux;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.HashSet;
import java.util.Set;

/**
 * CPU counts for the thread defaults. {@code availableProcessors()} counts hardware threads (and follows container
 * limits); island threads only pay off per physical core, so on Linux the cores this process may run on are counted
 * from {@code /sys}. Elsewhere, or if that fails, half the hardware threads are assumed to be cores (the old default).
 */
public final class Cpu {
    private Cpu() {
    }

    /** Hardware threads this process may use. */
    public static final int THREADS = Runtime.getRuntime().availableProcessors();
    /** Physical cores this process may use, never more than {@link #THREADS}. */
    public static final int CORES = Math.max(1, Math.min(THREADS, cores()));

    /** Default island threads besides the tick thread: one per core but one, at most 15. */
    public static int defaultIslandThreads() {
        return Math.max(0, Math.min(15, CORES - 1));
    }

    private static int cores() {
        try {
            String allowed = null;
            for (final String line : Files.readAllLines(Path.of("/proc/self/status"))) {
                if (line.startsWith("Cpus_allowed_list:")) {
                    allowed = line.substring(line.indexOf(':') + 1).trim();
                }
            }
            if (allowed == null || allowed.isEmpty()) {
                return THREADS / 2;
            }
            final Set<String> cores = new HashSet<>();
            for (final String part : allowed.split(",")) {
                final String[] range = part.trim().split("-");
                final int from = Integer.parseInt(range[0]), to = range.length > 1 ? Integer.parseInt(range[1]) : from;
                for (int cpu = from; cpu <= to; ++cpu) {
                    final Path topo = Path.of("/sys/devices/system/cpu/cpu" + cpu + "/topology");
                    cores.add(Files.readString(topo.resolve("physical_package_id")).trim() + ":" + Files.readString(topo.resolve("core_id")).trim());
                }
            }
            return cores.isEmpty() ? THREADS / 2 : cores.size();
        } catch (final Exception e) {
            return THREADS / 2;
        }
    }
}
