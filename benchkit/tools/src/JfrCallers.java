import jdk.jfr.consumer.RecordedEvent;
import jdk.jfr.consumer.RecordedFrame;
import jdk.jfr.consumer.RecordedStackTrace;
import jdk.jfr.consumer.RecordedThread;
import jdk.jfr.consumer.RecordingFile;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/**
 * Bottom-up view of one method on the main thread: how many samples have it on the stack (inclusive), how many
 * have it on top (self), and the caller chains that lead to it (innermost first).
 *
 * usage: java JfrCallers.java profile.jfr Class.method [depth=6] [top=25] [thread=Server thread]
 */
public final class JfrCallers {
    public static void main(String[] args) throws Exception {
        Path p = Path.of(args[0]);
        String target = args[1];
        int depth = args.length > 2 ? Integer.parseInt(args[2]) : 6;
        int top = args.length > 3 ? Integer.parseInt(args[3]) : 25;
        String threadName = args.length > 4 ? args[4] : "Server thread";
        Map<String, Long> chains = new HashMap<>(), selfChains = new HashMap<>();
        long total = 0, incl = 0, self = 0;
        try (RecordingFile rf = new RecordingFile(p)) {
            while (rf.hasMoreEvents()) {
                RecordedEvent e = rf.readEvent();
                if (!e.getEventType().getName().equals("jdk.ExecutionSample")) continue;
                RecordedThread t = e.getThread("sampledThread");
                if (t == null || !threadName.equals(t.getJavaName())) continue;
                RecordedStackTrace st = e.getStackTrace();
                if (st == null) continue;
                total++;
                List<RecordedFrame> fr = st.getFrames();
                int at = -1;
                for (int i = 0; i < fr.size(); i++) {
                    if (fr.get(i).isJavaFrame() && name(fr.get(i)).equals(target)) { at = i; break; }
                }
                if (at < 0) continue;
                incl++;
                StringBuilder sb = new StringBuilder();
                for (int i = at + 1, d = 0; i < fr.size() && d < depth; i++) {
                    if (!fr.get(i).isJavaFrame()) continue;
                    sb.append(d == 0 ? "" : " < ").append(name(fr.get(i))).append(':').append(fr.get(i).getLineNumber());
                    d++;
                }
                chains.merge(sb.toString(), 1L, Long::sum);
                if (at == 0) { self++; selfChains.merge(sb.toString(), 1L, Long::sum); }
            }
        }
        System.out.printf(Locale.ROOT, "%s: inclusive %.2f%%, self %.2f%% of %d main-thread samples%n",
                target, 100.0 * incl / Math.max(1, total), 100.0 * self / Math.max(1, total), total);
        System.out.println("== callers (inclusive) ==");
        print(chains, total, top);
        System.out.println("== callers (self) ==");
        print(selfChains, total, top);
    }

    static void print(Map<String, Long> m, long total, int k) {
        List<Map.Entry<String, Long>> l = new ArrayList<>(m.entrySet());
        l.sort((a, b) -> Long.compare(b.getValue(), a.getValue()));
        for (int i = 0; i < Math.min(k, l.size()); i++) {
            System.out.printf(Locale.ROOT, "%6.2f%%  %s%n", 100.0 * l.get(i).getValue() / Math.max(1, total), l.get(i).getKey());
        }
    }

    static String name(RecordedFrame f) {
        String c = f.getMethod().getType().getName();
        int dot = c.lastIndexOf('.');
        return (dot >= 0 ? c.substring(dot + 1) : c) + "." + f.getMethod().getName();
    }
}
