package diffluence;

import java.lang.reflect.Field;
import java.util.List;

/**
 * Verify mode for F3: the parallel spawn state must equal a serial vanilla recomputation (mob counts and the
 * ordered potential-charge list, compared by position and exact charge bits).
 */
public final class SpawnStateVerify {
    private SpawnStateVerify() {
    }

    public static long checks, fails;
    private static int logged;

    public static void compare(final net.minecraft.world.level.NaturalSpawner.SpawnState parallel,
                               final net.minecraft.world.level.NaturalSpawner.SpawnState reference,
                               final Object parallelCountsForLog) {
        checks++;
        boolean ok = parallel.getMobCategoryCounts().equals(reference.getMobCategoryCounts());
        try {
            final List<?> a = charges(parallel), b = charges(reference);
            ok &= a.size() == b.size();
            for (int i = 0; ok && i < a.size(); i++) {
                ok = sameCharge(a.get(i), b.get(i));
            }
        } catch (final ReflectiveOperationException e) {
            ok = false;
        }
        if (!ok) {
            fails++;
            if (logged++ < 10) {
                System.out.println("[Diffluence] verify parallelSpawnState MISMATCH parallel=" + parallelCountsForLog
                        + " reference=" + reference.getMobCategoryCounts());
            }
        }
    }

    private static List<?> charges(final Object state) throws ReflectiveOperationException {
        final Field fp = state.getClass().getDeclaredField("spawnPotential");
        fp.setAccessible(true);
        final Object calc = fp.get(state);
        final Field fc = calc.getClass().getDeclaredField("charges");
        fc.setAccessible(true);
        return (List<?>) fc.get(calc);
    }

    private static boolean sameCharge(final Object a, final Object b) throws ReflectiveOperationException {
        for (final Field f : a.getClass().getDeclaredFields()) {
            f.setAccessible(true);
            final Object va = f.get(a), vb = f.get(b);
            if (va instanceof Double da && vb instanceof Double db) {
                if (Double.doubleToRawLongBits(da) != Double.doubleToRawLongBits(db)) return false;
            } else if (va == null ? vb != null : !va.equals(vb)) {
                return false;
            }
        }
        return true;
    }

    public static String statsLine() {
        return "parallelSpawnState checks=" + checks + " semFail=" + fails;
    }
}
