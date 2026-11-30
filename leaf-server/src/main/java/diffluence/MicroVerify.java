package diffluence;

/** Verify-mode counters for the F8 single-thread items (inside-block effect flush skip, grass/mycelium base lookup). */
public final class MicroVerify {
    private MicroVerify() {
    }

    public static long flushChecks, flushFails, baseChecks, baseFails;
    private static int logged;

    /** A skipped flush must have had nothing to move. */
    public static void flushSkipped(final boolean allEmpty) {
        flushChecks++;
        if (!allEmpty) {
            flushFails++;
            if (logged++ < 20) System.out.println("[Diffluence] verify insideEffectSkip MISMATCH: skipped a flush with recorded effects");
        }
    }

    /** The cached base block must equal a fresh registry lookup. */
    public static void base(final Object cached, final Object fresh) {
        baseChecks++;
        if (!java.util.Objects.equals(cached, fresh)) {
            baseFails++;
            if (logged++ < 20) System.out.println("[Diffluence] verify snowyBaseCache MISMATCH cached=" + cached + " fresh=" + fresh);
        }
    }

    public static String statsLine() {
        return "insideEffectSkip checks=" + flushChecks + " semFail=" + flushFails + " snowyBaseCache checks=" + baseChecks + " semFail=" + baseFails;
    }
}
