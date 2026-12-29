package com.topstep.trading.fleet;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.SerializationFeature;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.topstep.trading.event.EngineTelemetry;
import com.topstep.trading.risk.PhaseTracker;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.time.Instant;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * V8 spec sections 2.2 and 2.5: {@code ~/topstep-trading/accounts.json}, the live assignment of every account and the
 * account-access override. Whatever is in here wins over {@code engine.properties}; a field that is absent falls back to
 * the properties file. Written through a temporary file on every change, so a crash leaves the old or the new content.
 *
 * <pre>
 * {"version":1,
 *  "accounts":{"A":{"strategy":"MM","phase":"EVAL","path":"STANDARD","accountClass":"PRACTICE","enabled":true,"paused":false}},
 *  "access":{"allowedAccounts":"PRACTICE"},
 *  "updatedAt":"2026-12-29T14:05:00Z","updatedBy":"dashboard"}
 * </pre>
 */
public final class AccountRuntimeState {

    public static final String FILE_NAME = "accounts.json";
    public static final int VERSION = 1;

    /** What the file may say about one account; every field is optional ({@code null} = not overridden). */
    public record Override(StrategyKind strategy, PhaseTracker.Phase phase, PayoutPath path, AccountClass accountClass,
                           Boolean enabled, Boolean paused) {
        public static final Override NONE = new Override(null, null, null, null, null, null);

        /** The configured account with this override applied. */
        public AccountConfig applyTo(AccountConfig base) {
            return new AccountConfig(base.key(), base.id(),
                    strategy != null ? strategy : base.strategy(),
                    phase != null ? phase : base.phase(),
                    path != null ? path : base.path(),
                    accountClass != null ? accountClass : base.accountClass(),
                    enabled != null ? enabled : base.enabled(),
                    paused != null ? paused : base.paused());
        }

        /** Everything of {@code c}, so a later edit of the properties file cannot silently change a dashboard decision. */
        public static Override of(AccountConfig c) {
            return new Override(c.strategy(), c.phase(), c.path(), c.accountClass(), c.enabled(), c.paused());
        }
    }

    private static final ObjectMapper JSON = new ObjectMapper().enable(SerializationFeature.INDENT_OUTPUT);

    private final Path file;
    private final Map<String, Override> accounts = new LinkedHashMap<>();
    /** {@code PRACTICE} | {@code SIMULATED}, or null when the properties file decides. */
    private String allowedAccounts;
    private Instant updatedAt;
    private String updatedBy;

    private AccountRuntimeState(Path file) { this.file = file; }

    /** Reads the file; a missing file is an empty state, an unreadable one is kept as {@code .bad} and treated as empty. */
    public static synchronized AccountRuntimeState load(Path file) {
        AccountRuntimeState s = new AccountRuntimeState(file);
        if (!Files.exists(file)) return s;
        try {
            JsonNode root = JSON.readTree(Files.readAllBytes(file));
            if (!root.isObject()) throw new IOException("not a JSON object");
            JsonNode acc = root.path("accounts");
            for (Iterator<Map.Entry<String, JsonNode>> it = acc.fields(); it.hasNext(); ) {
                Map.Entry<String, JsonNode> e = it.next();
                s.accounts.put(e.getKey(), parseOverride(e.getKey(), e.getValue()));
            }
            JsonNode access = root.path("access").path("allowedAccounts");
            s.allowedAccounts = access.isTextual() ? access.asText().trim().toUpperCase(java.util.Locale.ROOT) : null;
            s.updatedAt = root.path("updatedAt").isTextual() ? Instant.parse(root.get("updatedAt").asText()) : null;
            s.updatedBy = root.path("updatedBy").isTextual() ? root.get("updatedBy").asText() : null;
            return s;
        } catch (IOException | RuntimeException e) {
            Path bad = file.resolveSibling(file.getFileName() + ".bad");
            System.err.println("[ACCOUNTS] WARNING " + file + " cannot be used (" + e.getMessage() + "): the properties file decides. The old file is kept as " + bad);
            try {
                Files.move(file, bad, StandardCopyOption.REPLACE_EXISTING);
            } catch (IOException ex) {
                EngineTelemetry.error("AccountRuntimeState.load", ex);
            }
            return new AccountRuntimeState(file);
        }
    }

    private static Override parseOverride(String key, JsonNode n) {
        String p = "accounts.json " + key + ".";
        return new Override(
                n.hasNonNull("strategy") ? StrategyKind.parse(p + "strategy", n.get("strategy").asText()) : null,
                n.hasNonNull("phase") ? PhaseTracker.Phase.parse(p + "phase", n.get("phase").asText()) : null,
                n.hasNonNull("path") ? PayoutPath.parse(p + "path", n.get("path").asText()) : null,
                n.hasNonNull("accountClass") ? AccountClass.parse(p + "accountClass", n.get("accountClass").asText()) : null,
                n.hasNonNull("enabled") ? n.get("enabled").asBoolean() : null,
                n.hasNonNull("paused") ? n.get("paused").asBoolean() : null);
    }

    public Path path() { return file; }
    public synchronized Override of(String key) { return accounts.getOrDefault(key, Override.NONE); }
    public synchronized String allowedAccounts() { return allowedAccounts; }
    public synchronized Instant updatedAt() { return updatedAt; }
    public synchronized String updatedBy() { return updatedBy; }

    /** Remembers the whole effective account and writes the file. */
    public synchronized void put(AccountConfig account, String who, Instant now) {
        accounts.put(account.key(), Override.of(account));
        stamp(who, now);
        save();
    }

    /** @param policy {@code PRACTICE} | {@code SIMULATED}, or null to let the properties file decide again */
    public synchronized void setAllowedAccounts(String policy, String who, Instant now) {
        allowedAccounts = policy == null ? null : policy.trim().toUpperCase(java.util.Locale.ROOT);
        stamp(who, now);
        save();
    }

    private void stamp(String who, Instant now) {
        updatedAt = now;
        updatedBy = who == null || who.isBlank() ? "engine" : who;
    }

    private void save() {
        ObjectNode root = JSON.createObjectNode();
        root.put("version", VERSION);
        ObjectNode acc = root.putObject("accounts");
        for (Map.Entry<String, Override> e : accounts.entrySet()) {
            ObjectNode a = acc.putObject(e.getKey());
            Override o = e.getValue();
            if (o.strategy() != null) a.put("strategy", o.strategy().name());
            if (o.phase() != null) a.put("phase", o.phase().name());
            if (o.path() != null) a.put("path", o.path().name());
            if (o.accountClass() != null) a.put("accountClass", o.accountClass().name());
            if (o.enabled() != null) a.put("enabled", o.enabled());
            if (o.paused() != null) a.put("paused", o.paused());
        }
        if (allowedAccounts != null) root.putObject("access").put("allowedAccounts", allowedAccounts);
        if (updatedAt != null) root.put("updatedAt", updatedAt.toString());
        if (updatedBy != null) root.put("updatedBy", updatedBy);
        try {
            Files.createDirectories(file.toAbsolutePath().getParent());
            Path tmp = file.resolveSibling(file.getFileName() + ".tmp");
            Files.write(tmp, JSON.writeValueAsBytes(root));
            Files.move(tmp, file, StandardCopyOption.REPLACE_EXISTING);
        } catch (IOException e) {
            EngineTelemetry.error("AccountRuntimeState.save", e);
            System.err.println("[ACCOUNTS] ERROR cannot write " + file + ": " + e.getMessage() + " — a restart would forget this change");
        }
    }
}
