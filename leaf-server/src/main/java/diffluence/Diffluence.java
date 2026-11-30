package diffluence;

/** Process-wide Diffluence hooks (no work on hot paths). */
public final class Diffluence {
    private Diffluence() {
    }

    /** Called once when the server stops: prints verification results when {@code -Ddiffluence.verify=true}. */
    public static void onShutdown() {
        System.out.println("[Difflux] " + difflux.Islands.statsLine() + (difflux.Islands.STW_SITES.isEmpty() ? "" : " stwSites:" + difflux.Islands.stwSites()));
        if (!DiffluenceConfig.VERIFY) {
            return;
        }
        System.out.println("[Diffluence] verify " + PlayerIndex.statsLine());
        System.out.println("[Diffluence] verify waypointTable checks="
                + net.minecraft.server.waypoints.ServerWaypointManager.diffluenceVerifyChecks
                + " semFail=" + net.minecraft.server.waypoints.ServerWaypointManager.diffluenceVerifyFails);
        System.out.println("[Diffluence] verify " + SpawnStateVerify.statsLine() + " workers=" + Workers.PARALLELISM);
        System.out.println("[Diffluence] verify " + TrackerVerify.statsLine());
        System.out.println("[Diffluence] verify " + MicroVerify.statsLine());
    }
}
