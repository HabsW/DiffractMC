package diffluence;

/** Verify mode for F6: every pair skipped in the serial phase must still be a no-op for vanilla updatePlayer. */
public final class TrackerVerify {
    private TrackerVerify() {
    }

    public static long checks, fails;

    public static void check(final boolean unchanged) {
        checks++;
        if (!unchanged && fails++ < 20) {
            System.out.println("[Diffluence] verify parallelTracker MISMATCH (skipped pair would have changed)");
        }
    }

    public static String statsLine() {
        return "parallelTracker checks=" + checks + " semFail=" + fails;
    }
}
