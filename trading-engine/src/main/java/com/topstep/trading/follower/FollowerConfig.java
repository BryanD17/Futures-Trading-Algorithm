package com.topstep.trading.follower;

import com.topstep.trading.config.EngineConfig;
import com.topstep.trading.config.LucidProfiles;

import java.net.URI;
import java.time.LocalTime;
import java.util.Arrays;
import java.util.List;

/** Validated {@code follower.*} settings. {@link #toString()} shows no secret. */
record FollowerConfig(boolean dryRun, String url, String key, List<String> accounts, int maxContracts,
                      int maxAgeSeconds, int maxDriftTicks, LocalTime noEntryAfterEt, LocalTime flattenAtEt,
                      LocalTime reopenEt) {

    /** @throws IllegalArgumentException with a message that contains no secret */
    static FollowerConfig from(EngineConfig c) {
        boolean dryRun = c.getBoolean("follower.dryRun", true);
        String url = c.getString("follower.url", "").trim().replaceAll("/+$", "");
        String key = c.getString("follower.key", "").trim();
        List<String> accounts = Arrays.stream(c.getString("follower.accounts", "").split(","))
                .map(String::trim).filter(s -> !s.isEmpty()).toList();
        if (accounts.stream().distinct().count() != accounts.size()) {
            throw new IllegalArgumentException("follower.accounts lists an account twice");
        }
        int household = Integer.parseInt(LucidProfiles.common("max_accounts_total_household"));
        if (accounts.size() > household) {
            throw new IllegalArgumentException("follower.accounts: Lucid allows " + household + " accounts");
        }
        if (dryRun) {
            if (accounts.isEmpty()) accounts = List.of("DRY_RUN");
        } else {
            requireSafeUrl(url);
            if (key.isEmpty()) throw new IllegalArgumentException("follower.key is empty");
            // The JDK would refuse such a header with a message that quotes the key.
            if (!key.matches("[\\x21-\\x7E]+")) {
                throw new IllegalArgumentException("follower.key contains a space or a character that cannot be sent");
            }
            if (accounts.isEmpty()) throw new IllegalArgumentException("follower.accounts is empty");
        }
        // The profit of a funded account is unknown here, so its cap is the first scaling band.
        int cap = LucidProfiles.get(c.getString("follower.profile", LucidProfiles.DEFAULT_FUNDED)).scalingCapMicrosAt(0);
        return new FollowerConfig(dryRun, url, key, accounts,
                Math.max(0, Math.min(cap, c.getInt("follower.maxContracts", 6))),
                c.getInt("follower.maxAgeSeconds", 3), c.getInt("follower.maxDriftTicks", 12),
                LocalTime.parse(LucidProfiles.common("v6_no_entry_after_et")),
                LocalTime.parse(LucidProfiles.common("v6_flatten_at_et")),
                LocalTime.parse(LucidProfiles.common("session_open_et")));
    }

    /** The key travels in a header, so only https; plain http is accepted for a relay on this machine (tests). */
    private static void requireSafeUrl(String url) {
        URI u;
        try {
            u = URI.create(url);
        } catch (IllegalArgumentException e) {
            throw new IllegalArgumentException("follower.url is not a valid address");   // the cause would show it
        }
        boolean loopback = "127.0.0.1".equals(u.getHost());
        if (u.getHost() == null || !("https".equals(u.getScheme()) || loopback && "http".equals(u.getScheme()))) {
            throw new IllegalArgumentException("follower.url must be an https address");
        }
        if (u.getPath() != null && !u.getPath().isEmpty()) {
            throw new IllegalArgumentException("follower.url must be the bare API host, without a path "
                    + "(not the TradingView webhook address)");
        }
    }

    @Override
    public String toString() {
        return "follower{dryRun=" + dryRun + ", accounts=" + accounts.size() + ", maxContracts=" + maxContracts
                + ", maxAge=" + maxAgeSeconds + "s, maxDrift=" + maxDriftTicks + " ticks, url/key/names=****}";
    }
}
