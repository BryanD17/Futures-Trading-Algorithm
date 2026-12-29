package com.topstep.trading;

import com.topstep.trading.advice.AdvisorChain;
import com.topstep.trading.advice.SignalAdvisor;
import com.topstep.trading.config.EngineConfig;
import com.topstep.trading.entry.EntryPlanner;
import com.topstep.trading.strategy.LiveStrategy;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.stream.Collectors;

/** The one block to read after a LIVE start: which account, what is switched on, and which data is missing. */
final class BootSummary {

    private BootSummary() {}

    /** @param strategy what may send orders; a status that contains MISSING means it cannot trade */
    static String of(String account, String strategy, EntryPlanner.Settings entry, List<String> advisorStatus, boolean followerRunning) {
        List<String> l = new ArrayList<>();
        boolean combined = strategy.startsWith(LiveStrategy.COMBINED.name());
        boolean tss = strategy.startsWith(LiveStrategy.TSS.name());   // V8
        boolean momentum = !combined && !tss && !strategy.equals(LiveStrategy.V7.name());
        l.add("account    " + account);
        l.add("strategy   " + strategy);
        if (momentum) l.add("           V7 only logs (SHADOW): of what follows only the news pause touches momentum");
        if (tss) l.add("           V7 only logs (SHADOW): of what follows only the news pause touches TSS; TSS in mode SHADOW sends nothing at all");
        if (combined) l.add("           of what follows only the news pause touches the trades");
        l.add("entry      " + (!combined && !tss && entry.ladder()
                ? "ladder " + Arrays.stream(entry.weights()).mapToObj(String::valueOf).collect(Collectors.joining("-"))
                        + ", at most " + entry.maxContracts() + " contracts, unfilled limits cancelled after " + entry.ttlMinutes() + " min"
                : combined || tss ? "one limit order (no ladder)" : "one limit order (ladder OFF)"));
        l.addAll(advisorStatus);
        if (advisorStatus.stream().noneMatch(s -> s.startsWith("model"))) {
            l.add("model      " + (AdvisorChain.configuredMode("model") == SignalAdvisor.Mode.OFF ? "OFF" : "MISSING: not part of this build"));
        }
        l.add("follower   " + follower(followerRunning));
        List<String> missing = l.stream().filter(s -> s.contains("MISSING") && !s.startsWith("strategy")).map(s -> s.split(" ")[0]).toList();
        StringBuilder sb = new StringBuilder("\n==================== V7 BOOT SUMMARY ====================\n");
        l.forEach(s -> sb.append("  ").append(s).append('\n'));
        if (strategy.contains("MISSING")) sb.append("  !! NO ").append(combined ? "MOMENTUM " : "").append("TRADES: price history is missing; stop and start again to load it once more\n");
        sb.append(missing.isEmpty() ? "  data       nothing missing\n"
                : "  !! DATA MISSING for " + String.join(", ", missing) + ": trades pass those checks unchanged\n");
        return sb.append("=========================================================\n").toString();
    }

    private static String follower(boolean running) {
        EngineConfig c = EngineConfig.current();
        if (!c.getBoolean("follower.enabled", false)) return "OFF";
        if (!running) return "NOT STARTED: its settings are wrong, see the FOLLOWER error above";
        return c.getBoolean("follower.dryRun", true) ? "DRY RUN: logs only, sends nothing" : "ON: sends orders to the accounts in follower.accounts";
    }
}
