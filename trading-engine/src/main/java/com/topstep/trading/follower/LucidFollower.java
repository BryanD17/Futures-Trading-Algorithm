package com.topstep.trading.follower;

import com.topstep.trading.config.EngineConfig;
import com.topstep.trading.event.EngineTelemetry;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.nio.file.Path;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.function.Consumer;

/**
 * Copies the leader's confirmed fills to the owner's Lucid accounts (docs/v7/LUCID_FOLLOWER.md). Each account
 * has its own thread ({@link AccountMirror}), so a slow account delays neither the leader nor the others.
 */
public final class LucidFollower implements LeaderEvents {

    private static final Logger log = LoggerFactory.getLogger(LucidFollower.class);

    private static final Duration SHUTDOWN_WAIT = Duration.ofSeconds(20);

    private final List<AccountMirror> mirrors;

    private LucidFollower(List<AccountMirror> mirrors) { this.mirrors = mirrors; }

    /**
     * The follower configured by {@code follower.*}; {@link LeaderEvents#NONE} when it is off or its settings
     * are wrong. For the LIVE runner only: SIM and backtest fills must never be copied.
     */
    public static LeaderEvents fromConfig() {
        EngineConfig c = EngineConfig.current();
        if (!c.getBoolean("follower.enabled", false)) return NONE;
        try {
            return start(FollowerConfig.from(c), Path.of(System.getProperty("user.home"), "topstep-trading"),
                    Clock.systemUTC(), AccountMirror.Timing.LIVE);
        } catch (RuntimeException e) {
            EngineTelemetry.error("Follower.config", "FOLLOWER NOT STARTED: " + e.getMessage());
            return NONE;
        }
    }

    static LucidFollower start(FollowerConfig cfg, Path dir, Clock clock, AccountMirror.Timing timing) {
        List<AccountMirror> mirrors = new ArrayList<>();
        for (int i = 0; i < cfg.accounts().size(); i++) {
            String account = cfg.accounts().get(i);
            String label = "account " + (i + 1);
            Transport t = cfg.dryRun() ? new DryRunTransport(label)
                    : new Transport.Http(cfg.url(), cfg.key(), timing.http());
            mirrors.add(new AccountMirror(label, cfg, new CrossTradeRelay(t, account),
                    new MirrorStore(cfg.dryRun() ? null : dir, account), clock, timing));
        }
        mirrors.forEach(m -> m.peers(mirrors));
        mirrors.forEach(AccountMirror::start);
        log.info("[FOLLOWER] started: {}", cfg);
        return new LucidFollower(mirrors);
    }

    @Override
    public void onFill(String symbol, boolean isLong, int quantity, int leaderNet, double price, double stop,
                       double target, Instant filledAt) {
        each(m -> m.fill(symbol, isLong, quantity, leaderNet, price, stop, target, filledAt));
    }

    @Override
    public void onStopChanged(String symbol, double stop) { each(m -> m.levels(symbol, stop, Double.NaN)); }

    @Override
    public void onTargetChanged(String symbol, double target) { each(m -> m.levels(symbol, Double.NaN, target)); }

    @Override
    public void onReduced(String symbol, int leaderNet) { each(m -> m.leaderReduced(symbol)); }

    @Override
    public void onClosed(String symbol, String reason) { each(m -> m.leaderClosed(symbol, reason)); }

    @Override
    public void onFlattenAll(String reason) { each(m -> m.flattenAll(reason)); }

    @Override
    public void onKillSwitch(String reason) { each(m -> m.kill(reason)); }

    @Override
    public void onKillSwitchReset() { each(AccountMirror::killReset); }

    @Override
    public void onPrice(String symbol, double price, Instant at) { each(m -> m.price(symbol, price, at)); }

    @Override
    public void onLeaderSynced(Map<String, Integer> signedPositions) {
        each(m -> m.leaderSynced(signedPositions));
    }

    @Override
    public void shutdown() {
        long deadline = System.nanoTime() + SHUTDOWN_WAIT.toNanos();
        each(m -> m.stop(deadline));
        each(m -> {
            try {
                m.awaitStop();
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
        });
    }

    private void each(Consumer<AccountMirror> call) {
        for (AccountMirror m : mirrors) {
            try {
                call.accept(m);
            } catch (RuntimeException e) {
                EngineTelemetry.error("Follower.event", e);
            }
        }
    }
}
