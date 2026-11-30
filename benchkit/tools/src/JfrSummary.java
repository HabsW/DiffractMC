import jdk.jfr.consumer.RecordedEvent;
import jdk.jfr.consumer.RecordedFrame;
import jdk.jfr.consumer.RecordedStackTrace;
import jdk.jfr.consumer.RecordedThread;
import jdk.jfr.consumer.RecordingFile;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

/**
 * Summarise main-thread ("Server thread") CPU samples from a JFR file:
 * top-down call tree (pruned), inclusive hot methods, self hot methods, and entity-tick split.
 *
 * usage: java JfrSummary profile.jfr [minPct=0.8] [maxDepth=40] [thread=Server thread]
 */
public final class JfrSummary {
    static final String[] TRACKED = {
            "MinecraftServer.tickServer", "ServerLevel.tick", "EntityTickList.forEach", "ServerChunkCache.tickChunks",
            "NaturalSpawner.createState", "NaturalSpawner.diffluenceCreateState", "ChunkMap.collectSpawningChunks",
            "ChunkMap.newTrackerTick", "ChunkMap.diffluenceParallelTrackerTick", "ServerWaypointManager.updateWaypoint",
            "ServerWaypointManager.updatePlayer", "Entity.setPosRaw", "Level.getNoiseBiome", "BiomeManager.getBiome",
            "ServerChunkCache.getChunkAtIfLoadedImmediately", "ServerChunkCache.getChunkFallback",
            "ConcurrentChainedLong2ReferenceHashTable.getNode", "EntityGetter.getNearestPlayer", "ServerLevel.getNearestPlayer",
            "PlayerIndex.nearest", "PlayerIndex.nearestTargeting", "Mob.checkDespawn", "ActivationRange.activateEntities",
            "NaturalSpawner.spawnForChunk", "ServerLevel.tickChunk", "MinecraftServer.runAllTasksAtTickStart",
            "Workers.parallelFor", "ForkJoinPool.invoke"};
    static final class Node {
        final String name;
        long count;
        final Map<String, Node> kids = new HashMap<>();
        Node(String n) { name = n; }
    }

    public static void main(String[] args) throws Exception {
        Path p = Path.of(args[0]);
        double minPct = args.length > 1 ? Double.parseDouble(args[1]) : 0.8;
        int maxDepth = args.length > 2 ? Integer.parseInt(args[2]) : 40;
        String threadName = args.length > 3 ? args[3] : "Server thread";
        Node root = new Node("ROOT");
        Map<String, Long> incl = new HashMap<>(), self = new HashMap<>(), entity = new HashMap<>();
        Map<String, Long> threads = new HashMap<>();
        long total = 0, allSamples = 0;
        try (RecordingFile rf = new RecordingFile(p)) {
            while (rf.hasMoreEvents()) {
                RecordedEvent e = rf.readEvent();
                if (!e.getEventType().getName().equals("jdk.ExecutionSample")) continue;
                allSamples++;
                RecordedThread t = e.getThread("sampledThread");
                String tn = t == null ? "?" : t.getJavaName();
                threads.merge(tn == null ? "?" : tn.replaceAll("[0-9]+", "#"), 1L, Long::sum);
                if (tn == null || !tn.equals(threadName)) continue;
                RecordedStackTrace st = e.getStackTrace();
                if (st == null) continue;
                List<RecordedFrame> fr = st.getFrames();
                total++;
                Node n = root;
                n.count++;
                Set<String> seen = new HashSet<>();
                String prev = null;
                for (int i = fr.size() - 1, d = 0; i >= 0; i--) {
                    RecordedFrame f = fr.get(i);
                    if (!f.isJavaFrame()) continue;
                    String m = name(f);
                    if (seen.add(m)) incl.merge(m, 1L, Long::sum);
                    if (prev != null && prev.endsWith("ServerLevel.tickNonPassenger") ) {
                        entity.merge(m, 1L, Long::sum);
                    }
                    prev = m;
                    if (d < maxDepth) {
                        n = n.kids.computeIfAbsent(m, Node::new);
                        n.count++;
                        d++;
                    }
                }
                if (!fr.isEmpty()) self.merge(name(fr.get(0)), 1L, Long::sum);
            }
        }
        System.out.printf(Locale.ROOT, "main-thread samples: %d (all threads: %d)%n", total, allSamples);
        System.out.println("\n== samples by thread (top 12) ==");
        top(threads, allSamples, 12);
        System.out.println("\n== top-down tree (nodes >= " + minPct + "% of main-thread samples; single-child chains collapsed) ==");
        print(root, total, minPct, 0, new StringBuilder());
        System.out.println("\n== entity tick split (callee of ServerLevel.tickNonPassenger) ==");
        top(entity, total, 25);
        System.out.println("\n== inclusive hot methods (top 70) ==");
        top(incl, total, 70);
        System.out.println("\n== self hot methods (top 40) ==");
        top(self, total, 40);
        // stable per-phase measurements for feature ablations (inclusive main-thread samples, 2 ms period)
        System.out.println("\n== tracked phases (inclusive samples) ==");
        for (String m : TRACKED) {
            long c = 0;
            for (Map.Entry<String, Long> e : incl.entrySet()) if (e.getKey().equals(m)) c += e.getValue();
            System.out.printf(Locale.ROOT, "%10d  %6.2f%%  %s%n", c, 100.0 * c / Math.max(1, total), m);
        }
    }

    static String name(RecordedFrame f) {
        String c = f.getMethod().getType().getName();
        int dot = c.lastIndexOf('.');
        String shortC = dot >= 0 ? c.substring(dot + 1) : c;
        return shortC + "." + f.getMethod().getName();
    }

    static void top(Map<String, Long> m, long total, int k) {
        List<Map.Entry<String, Long>> l = new ArrayList<>(m.entrySet());
        l.sort((a, b) -> Long.compare(b.getValue(), a.getValue()));
        for (int i = 0; i < Math.min(k, l.size()); i++) {
            System.out.printf(Locale.ROOT, "%6.2f%%  %s%n", 100.0 * l.get(i).getValue() / Math.max(1, total), l.get(i).getKey());
        }
    }

    static void print(Node n, long total, double minPct, int depth, StringBuilder chain) {
        List<Node> kids = new ArrayList<>(n.kids.values());
        kids.sort((a, b) -> Long.compare(b.count, a.count));
        for (Node k : kids) {
            double pct = 100.0 * k.count / total;
            if (pct < minPct) continue;
            // collapse single dominant child chains
            Node cur = k;
            StringBuilder label = new StringBuilder(cur.name);
            int hops = 0;
            while (cur.kids.size() == 1 && hops < 30) {
                Node only = cur.kids.values().iterator().next();
                if (only.count != cur.count) break;
                cur = only;
                hops++;
                if (hops <= 2) label.append(" > ").append(cur.name);
            }
            if (hops > 2) label.append(" >..> ").append(cur.name);
            System.out.printf(Locale.ROOT, "%s%6.2f%%  %s%n", "  ".repeat(depth), pct, label);
            print(cur, total, minPct, depth + 1, chain);
        }
    }
}
