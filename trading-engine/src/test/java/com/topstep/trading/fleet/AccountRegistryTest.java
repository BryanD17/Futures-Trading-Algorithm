package com.topstep.trading.fleet;

import com.topstep.trading.config.EngineConfig;
import com.topstep.trading.config.EngineConfigLoader;
import com.topstep.trading.risk.PhaseTracker;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/** V8 spec 2.1, 2.2, 2.4, 2.5: the registry, its fallback, its validation, accounts.json and the change log. */
@DisplayName("AccountRegistry (V8 spec section 2)")
class AccountRegistryTest {

    @TempDir Path dir;
    private final Clock clock = Clock.fixed(Instant.parse("2026-12-29T14:05:00Z"), ZoneOffset.UTC);

    @BeforeEach
    @AfterEach
    void clean() {
        EngineConfig.reset();
        AccountAccess.resetForTests();
    }

    /** A config from -D style properties only (no file, no env), installed as THE config. */
    private static EngineConfig config(String... kv) {
        Map<String, String> sys = new HashMap<>();
        sys.put("engine.props", "NONE");
        for (int i = 0; i < kv.length; i += 2) sys.put(kv[i], kv[i + 1]);
        EngineConfig c = EngineConfigLoader.load(Map.of(), sys::get);
        EngineConfig.install(c);
        return c;
    }

    private static final String[] TWO = {
            "accounts.keys", "A,B",
            "accounts.A.id", "PRAC-TEST-A", "accounts.A.strategy", "MM", "accounts.A.phase", "EVAL", "accounts.A.path", "STANDARD",
            "accounts.B.id", "PRAC-TEST-B", "accounts.B.strategy", "TSS", "accounts.B.phase", "EVAL", "accounts.B.path", "CONSISTENCY"};

    private AccountRegistry load(EngineConfig c) {
        return AccountRegistry.load(c, () -> "PRAC-FALLBACK", dir, clock);
    }

    @Test
    @DisplayName("without accounts.keys: one account A from accountId + live.strategy + account.phase; COMBINED = MM")
    void singleAccountFallback() {
        AccountRegistry r = load(config("live.strategy", "COMBINED", "account.phase", "FUNDED"));
        assertThat(r.keys()).containsExactly("A");
        assertThat(r.isMultiAccount()).isFalse();
        assertThat(r.isConfiguredByKeys()).isFalse();
        AccountConfig a = r.get("A");
        assertThat(a.id()).isEqualTo("PRAC-FALLBACK");
        assertThat(a.strategy()).isEqualTo(StrategyKind.MM);
        assertThat(a.phase()).isEqualTo(PhaseTracker.Phase.FUNDED);
        assertThat(a.path()).isEqualTo(PayoutPath.STANDARD);
        assertThat(a.accountClass()).isEqualTo(AccountClass.PRACTICE);
        assertThat(a.enabled()).isTrue();
        assertThat(a.paused()).isFalse();
        // the default live.strategy (V7) and MOMENTUM are halves of Model 1
        assertThat(load(config()).get("A").strategy()).isEqualTo(StrategyKind.MM);
        assertThat(load(config("live.strategy", "MOMENTUM")).get("A").strategy()).isEqualTo(StrategyKind.MM);
        // topstep.accountId wins over the credentials fallback
        assertThat(load(config("topstep.accountId", "PRAC-SYSPROP")).get("A").id()).isEqualTo("PRAC-SYSPROP");
        // the class follows the API name unless accounts.A.class says otherwise (a Combine is not labelled PRACTICE);
        // a Combine still needs the SIMULATED policy, as spec 2.5 says
        assertThatThrownBy(() -> load(config("topstep.accountId", "50KTC-SKU-V2-1-2")))
                .isInstanceOf(IllegalStateException.class).hasMessageContaining("needs topstep.allowedAccounts=SIMULATED");
        AccountAccess.resetForTests();
        assertThat(load(config("topstep.accountId", "50KTC-SKU-V2-1-2", "topstep.allowedAccounts", "SIMULATED")).get("A").accountClass())
                .isEqualTo(AccountClass.COMBINE);
        AccountAccess.resetForTests();
        assertThat(load(config("topstep.accountId", "50KTC-SKU-V2-1-2", "accounts.A.class", "PRACTICE")).get("A").accountClass())
                .isEqualTo(AccountClass.PRACTICE);
        // nothing was written: an unchanged single-account setup leaves no accounts.json behind
        assertThat(Files.exists(dir.resolve("accounts.json"))).isFalse();
    }

    @Test
    @DisplayName("accounts.keys=A,B: every key parsed, in order, masked ids")
    void twoAccounts() {
        AccountRegistry r = load(config(TWO));
        assertThat(r.keys()).containsExactly("A", "B");
        assertThat(r.isMultiAccount()).isTrue();
        assertThat(r.get("B").strategy()).isEqualTo(StrategyKind.TSS);
        assertThat(r.get("B").path()).isEqualTo(PayoutPath.CONSISTENCY);
        assertThat(r.byId("prac-test-b")).isPresent();
        assertThat(r.byId("nobody")).isEmpty();
        assertThat(r.enabledIds()).containsExactly("PRAC-TEST-A", "PRAC-TEST-B");
        assertThat(r.describe()).contains("A=MM EVAL STANDARD PRACTICE id ****ST-A").doesNotContain("PRAC-TEST-A");
        assertThatThrownBy(() -> r.get("C")).isInstanceOf(IllegalArgumentException.class).hasMessageContaining("no account 'C'");
    }

    @Test
    @DisplayName("boot validation stops with a clear error: same id twice, unknown strategy, nothing to trade, missing id")
    void validation() {
        assertThatThrownBy(() -> load(config("accounts.keys", "A,B", "accounts.A.id", "PRAC-SAME", "accounts.A.strategy", "MM",
                "accounts.B.id", "PRAC-SAME", "accounts.B.strategy", "TSS")))
                .isInstanceOf(IllegalStateException.class).hasMessageContaining("same id");
        assertThatThrownBy(() -> load(config("accounts.keys", "A", "accounts.A.id", "PRAC-X", "accounts.A.strategy", "SCALPER")))
                .hasMessageContaining("accounts.A.strategy='SCALPER'");
        assertThatThrownBy(() -> load(config("accounts.keys", "A,B", "accounts.A.id", "PRAC-1", "accounts.A.strategy", "NONE",
                "accounts.B.id", "PRAC-2", "accounts.B.strategy", "NONE")))
                .hasMessageContaining("nothing would trade");
        assertThatThrownBy(() -> load(config("accounts.keys", "A", "accounts.A.strategy", "MM")))
                .hasMessageContaining("accounts.A.id is missing");
        assertThatThrownBy(() -> load(config("accounts.keys", "A", "accounts.A.id", "PRAC-1", "accounts.A.strategy", "MM", "accounts.A.phase", "LIVE")))
                .hasMessageContaining("accounts.A.phase='LIVE'");
        assertThatThrownBy(() -> load(config("accounts.keys", "A,A", "accounts.A.id", "PRAC-1", "accounts.A.strategy", "MM")))
                .hasMessageContaining("twice");
        assertThatThrownBy(() -> load(config("live.strategy", "SCALP"))).hasMessageContaining("live.strategy='SCALP'");
    }

    @Test
    @DisplayName("spec 2.5: a COMBINE or XFA account under the PRACTICE policy stops the boot; SIMULATED lets it through")
    void accountClassNeedsPolicy() {
        String[] combine = {"accounts.keys", "A", "accounts.A.id", "50KTC-TEST", "accounts.A.strategy", "MM", "accounts.A.class", "COMBINE"};
        assertThatThrownBy(() -> load(config(combine)))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("accounts.A.class=COMBINE needs topstep.allowedAccounts=SIMULATED");
        AccountAccess.resetForTests();
        List<String> withPolicy = new ArrayList<>(List.of(combine));
        withPolicy.addAll(List.of("topstep.allowedAccounts", "SIMULATED"));
        AccountRegistry r = load(config(withPolicy.toArray(String[]::new)));
        assertThat(r.get("A").accountClass()).isEqualTo(AccountClass.COMBINE);
        assertThat(AccountClass.parse("x", "xfa").requiredPolicy()).isEqualTo("SIMULATED");
        assertThat(AccountClass.ofApiName("PRAC-V2-1-2")).isEqualTo(AccountClass.PRACTICE);
        assertThat(AccountClass.ofApiName("50KTC-V2-9")).isEqualTo(AccountClass.COMBINE);
        assertThat(AccountClass.ofApiName("EXPRESS-V2-1")).isEqualTo(AccountClass.XFA);
    }

    @Test
    @DisplayName("spec 2.2 / 2.4: a change is written to accounts.json (which then overrides the file) and to the change log")
    void updatePersistsAndLogs() throws Exception {
        AccountRegistry r = load(config(TWO));
        AccountConfig b = r.update("B", new AccountRegistry.Patch(null, null, null, null, null, true), "dashboard", AccountRegistry.FlatCheck.ALWAYS_FLAT);
        assertThat(b.paused()).isTrue();
        AccountConfig a = r.update("A", new AccountRegistry.Patch(StrategyKind.TSS, PhaseTracker.Phase.FUNDED, PayoutPath.CONSISTENCY, null, null, null),
                "dashboard", AccountRegistry.FlatCheck.ALWAYS_FLAT);
        assertThat(a.strategy()).isEqualTo(StrategyKind.TSS);
        String json = Files.readString(dir.resolve("accounts.json"));
        assertThat(json).contains("\"version\" : 1", "\"B\"", "\"paused\" : true", "\"strategy\" : \"TSS\"", "\"updatedBy\" : \"dashboard\"",
                "\"updatedAt\" : \"2026-12-29T14:05:00Z\"");
        assertThat(json).as("ids never go to the json").doesNotContain("PRAC-TEST");

        // a fresh registry on the same properties reads the override
        EngineConfig.reset();
        AccountAccess.resetForTests();
        AccountRegistry again = load(config(TWO));
        assertThat(again.get("B").paused()).isTrue();
        assertThat(again.get("A").strategy()).isEqualTo(StrategyKind.TSS);
        assertThat(again.get("A").phase()).isEqualTo(PhaseTracker.Phase.FUNDED);

        List<AccountChangeLog.Change> log = again.changes(10);
        assertThat(log).extracting(AccountChangeLog.Change::field).containsExactly("path", "phase", "strategy", "paused");
        assertThat(log.get(3).account()).isEqualTo("B");
        assertThat(log.get(2)).satisfies(c -> {
            assertThat(c.before()).isEqualTo("MM");
            assertThat(c.after()).isEqualTo("TSS");
            assertThat(c.who()).isEqualTo("dashboard");
            assertThat(c.at()).isEqualTo(clock.instant());
        });
        assertThat(Files.readAllLines(dir.resolve("account_changes.log"))).hasSize(4)
                .first().asString().isEqualTo("2026-12-29T14:05:00Z | dashboard | B | paused | false -> true");
        // an empty patch and a no-op patch change nothing
        assertThat(again.update("B", new AccountRegistry.Patch(null, null, null, null, null, true), "x", AccountRegistry.FlatCheck.ALWAYS_FLAT).paused()).isTrue();
        assertThat(again.changes(10)).hasSize(4);
    }

    @Test
    @DisplayName("invariant 3: a strategy or phase change on a non-flat account is refused; pause/enable/path are not")
    void notFlatRefusesStrategyAndPhase() {
        AccountRegistry r = load(config(TWO));
        AccountRegistry.FlatCheck notFlat = key -> key.equals("A") ? "LONG 5 MNQ open" : null;
        assertThatThrownBy(() -> r.update("A", new AccountRegistry.Patch(StrategyKind.TSS, null, null, null, null, null), "dashboard", notFlat))
                .isInstanceOf(AccountRegistry.NotFlatException.class)
                .hasMessageContaining("must be flat").hasMessageContaining("LONG 5 MNQ open");
        assertThatThrownBy(() -> r.update("A", new AccountRegistry.Patch(null, PhaseTracker.Phase.FUNDED, null, null, null, null), "dashboard", notFlat))
                .isInstanceOf(AccountRegistry.NotFlatException.class);
        assertThat(r.get("A").strategy()).as("nothing changed").isEqualTo(StrategyKind.MM);
        assertThat(r.update("A", new AccountRegistry.Patch(null, null, PayoutPath.CONSISTENCY, null, null, true), "dashboard", notFlat).paused()).isTrue();
        // the same strategy again is not a change and needs no flat account
        assertThat(r.update("A", new AccountRegistry.Patch(StrategyKind.MM, null, null, null, null, null), "dashboard", notFlat).strategy()).isEqualTo(StrategyKind.MM);
        // B is flat
        assertThat(r.update("B", new AccountRegistry.Patch(StrategyKind.NONE, null, null, null, null, null), "dashboard", notFlat).strategy()).isEqualTo(StrategyKind.NONE);
    }

    @Test
    @DisplayName("invariant 6: every enabled id goes through the verifier; one refusal stops the boot")
    void verifyEveryId() throws Exception {
        AccountRegistry r = load(config(TWO));
        List<String> seen = new ArrayList<>();
        r.verifyWith(ids -> seen.addAll(ids.keySet()));
        assertThat(seen).containsExactly("PRAC-TEST-A", "PRAC-TEST-B");
        assertThatThrownBy(() -> r.verifyWith(ids -> {
            for (String id : ids.keySet()) if (id.endsWith("B")) throw new java.io.IOException("ACCOUNT REFUSED '" + id + "'");
        })).isInstanceOf(java.io.IOException.class).hasMessageContaining("ACCOUNT REFUSED");
        // a disabled account is not logged in to and not verified
        r.update("B", new AccountRegistry.Patch(null, null, null, null, false, null), "dashboard", AccountRegistry.FlatCheck.ALWAYS_FLAT);
        seen.clear();
        r.verifyWith(ids -> seen.addAll(ids.keySet()));
        assertThat(seen).containsExactly("PRAC-TEST-A");
    }

    @Test
    @DisplayName("spec 2.5: widening the access policy needs the typed account name and waits for a restart; narrowing is immediate")
    void accessSwitch() throws Exception {
        AccountRegistry r = load(config(TWO));
        AccountRegistry.AccessView v = r.access();
        assertThat(v.policy()).isEqualTo("PRACTICE");
        assertThat(v.effectiveAtRestart()).isFalse();
        assertThat(v.accountsAffected()).isEmpty();

        assertThatThrownBy(() -> r.setAccess("SIMULATED", null, "dashboard")).isInstanceOf(IllegalArgumentException.class).hasMessageContaining("confirmAccountName");
        assertThatThrownBy(() -> r.setAccess("SIMULATED", "PRAC-TEST-X", "dashboard")).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> r.setAccess("LIVE", "PRAC-TEST-A", "dashboard")).isInstanceOf(IllegalArgumentException.class).hasMessageContaining("PRACTICE or SIMULATED");
        assertThat(AccountAccess.effective()).isEqualTo("PRACTICE");

        v = r.setAccess("SIMULATED", "PRAC-TEST-A", "dashboard");
        assertThat(v.policy()).isEqualTo("SIMULATED");
        assertThat(v.effectiveAtRestart()).as("widening waits for the next start").isTrue();
        assertThat(v.effectiveNow()).isEqualTo("PRACTICE");
        assertThat(AccountAccess.effective()).as("the guard still applies PRACTICE in this process").isEqualTo("PRACTICE");
        assertThat(Files.readString(dir.resolve("accounts.json"))).contains("\"allowedAccounts\" : \"SIMULATED\"");
        assertThat(r.changes(1).get(0)).satisfies(c -> {
            assertThat(c.account()).isEqualTo("fleet");
            assertThat(c.field()).isEqualTo("topstep.allowedAccounts");
            assertThat(c.after()).isEqualTo("SIMULATED");
        });

        // the next start reads SIMULATED from accounts.json and boots with it
        EngineConfig.reset();
        AccountAccess.resetForTests();
        AccountRegistry next = load(config(TWO));
        assertThat(AccountAccess.effective()).isEqualTo("SIMULATED");
        assertThat(next.access().effectiveAtRestart()).isFalse();

        // narrowing applies at once, no confirmation needed
        v = next.setAccess("PRACTICE", null, "dashboard");
        assertThat(v.policy()).isEqualTo("PRACTICE");
        assertThat(v.effectiveAtRestart()).isFalse();
        assertThat(AccountAccess.effective()).isEqualTo("PRACTICE");
    }

    @Test
    @DisplayName("a broken accounts.json is set aside as .bad and the properties file decides")
    void brokenRuntimeState() throws Exception {
        Files.writeString(dir.resolve("accounts.json"), "{not json");
        AccountRegistry r = load(config(TWO));
        assertThat(r.get("A").strategy()).isEqualTo(StrategyKind.MM);
        assertThat(Files.exists(dir.resolve("accounts.json.bad"))).isTrue();
        assertThat(Files.exists(dir.resolve("accounts.json"))).isFalse();
    }
}
