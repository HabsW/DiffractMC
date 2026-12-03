package difflux;

import java.util.ArrayList;
import java.util.List;
import org.bukkit.command.Command;
import org.bukkit.command.CommandSender;

/** {@code /difflux}: island and pause counters since the start (the same line the shutdown log prints). */
public final class DiffluxCommand extends Command {
    public DiffluxCommand(final String name) {
        super(name);
        this.description = "Shows Difflux island and pause counters";
        this.usageMessage = "/difflux";
        this.setPermission("difflux.command");
    }

    @Override
    public boolean execute(final CommandSender sender, final String commandLabel, final String[] args) {
        if (!this.testPermission(sender)) {
            return true;
        }
        sender.sendMessage(diffluence.DiffluenceVersion.describe());
        final String status = Islands.fallbackStatus();
        if (status == null) {
            sender.sendMessage(net.kyori.adventure.text.Component.text(Islands.ENABLED && Islands.THREADS > 0
                    ? "Multicore ticking: on" : "Multicore ticking: off", net.kyori.adventure.text.format.NamedTextColor.GREEN));
        } else {
            for (final String line : status.split("\n")) {
                sender.sendMessage(net.kyori.adventure.text.Component.text(line, net.kyori.adventure.text.format.NamedTextColor.RED));
            }
        }
        for (final String line : lines(Islands.statsLine())) {
            sender.sendMessage(line);
        }
        return true;
    }

    /** key=value pairs, four per line; the per-plugin and per-event lists on their own lines. */
    static List<String> lines(final String stats) {
        final List<String> out = new ArrayList<>();
        StringBuilder sb = new StringBuilder();
        int n = 0;
        for (final String token : stats.split(" ")) {
            if (token.isEmpty() || token.equals("islands")) {
                continue;
            }
            final boolean own = token.startsWith("pausesBy") || token.startsWith("reach");
            if (own || n == 4) {
                if (sb.length() > 0) {
                    out.add(sb.toString());
                }
                sb = new StringBuilder();
                n = 0;
            }
            if (sb.length() > 0) {
                sb.append("  ");
            }
            sb.append(token.replace(",", ", "));
            n = own ? 4 : n + 1;
        }
        if (sb.length() > 0) {
            out.add(sb.toString());
        }
        return out;
    }
}
