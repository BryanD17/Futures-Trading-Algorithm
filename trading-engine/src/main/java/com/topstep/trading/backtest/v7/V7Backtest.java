package com.topstep.trading.backtest.v7;

import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.LoggerContext;
import com.topstep.trading.advice.AdvisorChain;
import com.topstep.trading.advice.Advisors;
import com.topstep.trading.backtest.BacktestCosts;
import com.topstep.trading.config.EngineConfig;
import com.topstep.trading.domain.ContractSpecs;
import com.topstep.trading.orderflow.DatabentoTradesCsv;
import com.topstep.trading.strategy.stdvote.ScalpConfig;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.io.OutputStream;
import java.io.PrintStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.function.Supplier;
import java.util.stream.Stream;

/**
 * Command line of the V7 backtest; see docs/v7/BACKTEST.md.
 * Reads files and writes three files. It never connects to a broker and never sends an order.
 */
public final class V7Backtest {

    static final String USAGE = """
            --mnq PATH          MNQ 1m bars: a file or a folder (Databento CSV, tape JSON, bars CSV)
            --mes PATH          MES 1m bars
            --out DIR           output folder (default data/backtest_v7)
            --symbol MNQ|MES    which one is traded; the other is the SMT feed (default MNQ)
            --advisors LIST     e.g. news=ACTIVE,gex=SHADOW ; repeat for more scenarios
            --trades PATH       Databento trades CSV (plain or .gz) of the traded symbol, for the orderflow advisor
            --trades-symbol S   its symbol column value, needed when the file holds more than one instrument
            --exits LIST        LIVE,T1 (default both)
            --account NAME      TOPSTEP_50K (default) or LUCID_FLEX_50K_EVAL
            --contracts N       size cap for every variant (default entry.ladder.maxContracts)
            --max-trades-day N  default 3
            --through-ticks N   ticks price must trade through a limit (default 1; 0 = touch)
            --warmup-days N     history fed to the strategy after a roll (default 30)
            --prior-trials N    variants already tried in earlier runs (default 0)
            """;

    record Options(Path mnq, Path mes, Path out, String symbol, List<SignalReplay.Scenario> scenarios, List<FillModel.Exit> exits,
                   String account, int contracts, int maxTradesPerDay, FillModel.Params fill, int warmupDays, int priorTrials,
                   Path trades, String tradesSymbol) {

        static Options parse(String... args) {
            Map<String, String> one = new LinkedHashMap<>();
            List<SignalReplay.Scenario> scenarios = new ArrayList<>();
            List<String> known = List.of("--mnq", "--mes", "--out", "--symbol", "--exits", "--account", "--contracts",
                    "--max-trades-day", "--through-ticks", "--warmup-days", "--prior-trials", "--trades", "--trades-symbol");
            for (int i = 0; i < args.length; i += 2) {
                if (i + 1 == args.length) throw new IllegalArgumentException(args[i] + " needs a value");
                if (args[i].equals("--advisors")) scenarios.add(SignalReplay.Scenario.parse(args[i + 1]));
                else if (known.contains(args[i])) one.put(args[i], args[i + 1]);
                else throw new IllegalArgumentException("unknown option " + args[i]);
            }
            for (String need : List.of("--mnq", "--mes")) {
                if (!one.containsKey(need)) throw new IllegalArgumentException(need + " is required");
            }
            EngineConfig cfg = EngineConfig.current();
            String symbol = one.getOrDefault("--symbol", "MNQ");
            if (!List.of("MNQ", "MES").contains(symbol)) throw new IllegalArgumentException("--symbol wants MNQ or MES");
            List<FillModel.Exit> exits = new ArrayList<>();
            for (String e : one.getOrDefault("--exits", "LIVE,T1").split(",")) {
                FillModel.Exit x = FillModel.Exit.valueOf(e.trim().toUpperCase(Locale.ROOT));
                if (!exits.contains(x)) exits.add(x);
            }
            if (!exits.contains(FillModel.Exit.LIVE)) exits.add(0, FillModel.Exit.LIVE); // the headline needs it
            FillModel.Params fill = new FillModel.Params(number(one, "--through-ticks", 1, 0),
                    new BacktestCosts(ContractSpecs.tickValue(symbol)).getSlippageTicks(), cfg.getInt("entry.ladder.ttlMinutes", 90));
            return new Options(Path.of(one.get("--mnq")), Path.of(one.get("--mes")), Path.of(one.getOrDefault("--out", "data/backtest_v7")),
                    symbol, List.copyOf(scenarios), exits, one.getOrDefault("--account", "TOPSTEP_50K"),
                    number(one, "--contracts", cfg.getInt("entry.ladder.maxContracts", 6), 1), number(one, "--max-trades-day", 3, 1),
                    fill, number(one, "--warmup-days", 30, 0), number(one, "--prior-trials", 0, 0),
                    one.containsKey("--trades") ? Path.of(one.get("--trades")) : null, one.get("--trades-symbol"));
        }

        private static int number(Map<String, String> one, String name, int def, int min) {
            int v = one.containsKey(name) ? Integer.parseInt(one.get(name)) : def;
            if (v < min) throw new IllegalArgumentException(name + " must be at least " + min);
            return v;
        }
    }

    record Run(BarSeries bars, SignalReplay.Result replay, Map<AccountSim.Variant, AccountSim.Result> results, Report report) {}

    private V7Backtest() {}

    public static void main(String[] args) throws IOException {
        // Reproducible by default: the owner's engine.properties is used only when named with -Dengine.props=...
        if (System.getProperty("engine.props") == null) System.setProperty("engine.props", "NONE");
        PrintStream console = System.out;
        Options opt;
        Run run;
        long t0 = System.nanoTime();
        try {
            opt = Options.parse(args);
            // The engine prints several lines per bar; over years of bars that is all noise.
            silenceLogs();
            System.setOut(new PrintStream(OutputStream.nullOutputStream()));
            run = run(opt, chain(opt.scenarios()));
        } catch (IllegalArgumentException | IOException e) {
            System.setOut(console);
            System.err.println("ERROR: " + e.getMessage() + "\n\n" + USAGE);
            System.exit(2);
            return;
        }
        System.setOut(console);
        run.report().write(opt.out());
        String md = run.report().markdown();
        console.println(md.substring(0, md.indexOf("\n## In-sample")));
        double msPer1k = run.replay().nanos() / 1e6 / (run.replay().barsFed() / 1000.0);
        console.printf(Locale.ROOT, "%n%,d bars fed, %.1f ms per 1,000 bars, %.1f s in total%n", run.replay().barsFed(), msPer1k,
                (System.nanoTime() - t0) / 1e9);
        console.println("Wrote report.md, trades.csv and setups.csv to " + opt.out().toAbsolutePath());
    }

    /**
     * Some advisors load their data file when they are built, and only if their mode is not OFF (GexAdvisor).
     * So the chain is built with every advisor a scenario names switched to SHADOW; the modes are put back at once.
     */
    static AdvisorChain chain(List<SignalReplay.Scenario> scenarios) {
        Map<String, String> before = new LinkedHashMap<>();
        for (SignalReplay.Scenario s : scenarios) {
            for (String name : s.modes().keySet()) {
                String key = "advisor." + name + ".mode";
                if (before.containsKey(key)) continue;
                before.put(key, System.getProperty(key));
                if (System.getProperty(key) == null) System.setProperty(key, "SHADOW");
            }
        }
        try {
            return Advisors.defaultChain();
        } finally {
            before.forEach((k, v) -> {
                if (v == null) System.clearProperty(k);
            });
        }
    }

    static Run run(Options opt, AdvisorChain chain) throws IOException {
        BarSeries mnq = BarSeries.build("MNQ", BarFiles.load(opt.mnq(), "MNQ"));
        BarSeries mes = BarSeries.build("MES", BarFiles.load(opt.mes(), "MES"));
        BarSeries bars = opt.symbol().equals("MNQ") ? mnq : mes;
        BarSeries smt = bars == mnq ? mes : mnq;
        SignalReplay.Result replay;
        try (DatabentoTradesCsv trades = opt.trades() == null ? null : DatabentoTradesCsv.open(opt.trades(), opt.tradesSymbol(), null)) {
            replay = isolated(() -> new SignalReplay(bars, smt, opt.warmupDays(), opt.fill().ttlMinutes(), chain, opt.scenarios(), trades).run());
        }
        AccountSim.Rules rules = new AccountSim.Rules(AccountSim.Account.of(opt.account()), ScalpConfig.activeRiskLimits().getRiskPerTrade(),
                opt.contracts(), opt.maxTradesPerDay(), new BacktestCosts(ContractSpecs.tickValue(bars.root)).getCommissionPerSide());
        AccountSim sim = new AccountSim(bars, new FillModel(bars, opt.fill()), rules);
        List<String> labels = new ArrayList<>(List.of(""));
        opt.scenarios().forEach(s -> labels.add(s.label()));
        Map<AccountSim.Variant, AccountSim.Result> results = new LinkedHashMap<>();
        for (String label : labels) {
            for (FillModel.Exit exit : opt.exits()) {
                for (AccountSim.Entry entry : AccountSim.Entry.values()) {
                    AccountSim.Variant v = new AccountSim.Variant(entry, exit, label);
                    results.put(v, sim.run(v, replay.setups()));
                }
            }
        }
        return new Run(bars, replay, results, new Report(opt, bars, smt, replay, results, sim, rules));
    }

    /**
     * The strategy appends to observation files under data/ (OTE agreement counters, profile simulator).
     * Point them at a throw-away folder so a replay never mixes with the owner's live statistics.
     */
    private static <T> T isolated(Supplier<T> work) throws IOException {
        Path tmp = Files.createTempDirectory("backtest-v7");
        Map<String, String> before = new LinkedHashMap<>();
        for (String key : List.of("ote.stats.file", "profile.sim.file")) {
            before.put(key, System.getProperty(key));
            System.setProperty(key, tmp.resolve(key).toString());
        }
        try {
            return work.get();
        } finally {
            before.forEach((k, v) -> {
                if (v == null) System.clearProperty(k); else System.setProperty(k, v);
            });
            try (Stream<Path> files = Files.walk(tmp)) {
                for (Path f : files.sorted(Comparator.reverseOrder()).toList()) Files.delete(f);
            }
        }
    }

    /** The engine's log file belongs to the live engine too: a replay writes nothing to it. */
    private static void silenceLogs() {
        if (LoggerFactory.getILoggerFactory() instanceof LoggerContext c) {
            c.getLoggerList().forEach(l -> l.setLevel(Level.OFF));
        }
    }
}
