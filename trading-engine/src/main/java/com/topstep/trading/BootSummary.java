package com.topstep.trading;

import com.topstep.trading.advice.AdvisorChain;
import com.topstep.trading.advice.SignalAdvisor;
import com.topstep.trading.config.EngineConfig;
import com.topstep.trading.entry.EntryPlanner;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.stream.Collectors;

/** The one block to read after a LIVE start: which account, what is switched on, and which data is missing. */
final class BootSummary {

    private BootSummary() {}

    static String of(String account, EntryPlanner.Settings entry, List<String> advisorStatus, boolean followerRunning) {
        List<String> l = new ArrayList<>();
        l.add("account    " + account);
        l.add("entry      " + (entry.ladder()
                ? "ladder " + Arrays.stream(entry.weights()).mapToObj(String::valueOf).collect(Collectors.joining("-"))
                        + ", at most " + entry.maxContracts() + " contracts, unfilled limits cancelled after " + entry.ttlMinutes() + " min"
                : "one limit order (ladder OFF)"));
        l.addAll(advisorStatus);
        if (advisorStatus.stream().noneMatch(s -> s.startsWith("model"))) {
            l.add("model      " + (AdvisorChain.configuredMode("model") == SignalAdvisor.Mode.OFF ? "OFF" : "MISSING: not part of this build"));
        }
        l.add("follower   " + follower(followerRunning));
        List<String> missing = l.stream().filter(s -> s.contains("MISSING")).map(s -> s.split(" ")[0]).toList();
        StringBuilder sb = new StringBuilder("\n==================== V7 BOOT SUMMARY ====================\n");
        l.forEach(s -> sb.append("  ").append(s).append('\n'));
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
