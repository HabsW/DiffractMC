package diffluence;

/** Release identity (updated at release time together with gradle.properties diffluenceVersion). */
public final class DiffluenceVersion {
    private DiffluenceVersion() {
    }

    public static final String VERSION = "1.0.0";
    public static final String PAPER_BASE = "Paper 26.3 build 263 (894b2e1e)";

    public static String describe() {
        return "Diffluence " + VERSION + " - exact multicore Paper fork based on " + PAPER_BASE;
    }
}
