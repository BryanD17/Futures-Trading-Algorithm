package com.topstep.api.controller;

import com.topstep.trading.EngineFacade;
import com.topstep.trading.LiveTradingDisabledException;
import com.topstep.trading.config.EngineConfig;
import com.topstep.trading.fleet.AccountAccess;
import com.topstep.trading.fleet.AccountFeed;
import com.topstep.trading.fleet.AccountView;
import com.topstep.trading.fleet.Fleet;
import com.topstep.trading.fleet.Side;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.autoconfigure.web.servlet.WebMvcTest;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.MockMvc;

import java.nio.file.Path;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.hamcrest.Matchers.containsString;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.patch;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * V8 spec section 6 against the real registry on a temporary directory: the single-account fallback answers,
 * controls keep the 403 gate, a non-flat account answers 409 (invariant 3), the hedge and change endpoints.
 */
@WebMvcTest(controllers = {AccountsController.class, HedgeController.class, ChangesController.class, FleetAccessController.class, StrategiesController.class})
@AutoConfigureMockMvc
@DisplayName("V8 fleet endpoints (/api/accounts, /api/hedge, /api/changes, /api/fleet/access)")
class FleetControllersTest {

    @Autowired
    MockMvc mockMvc;

    @TempDir
    Path dir;

    private Fleet fleet;

    @BeforeEach
    void freshFleet() {
        System.clearProperty("live.enabled");
        AccountAccess.resetForTests();
        fleet = Fleet.create(EngineConfig.current(), () -> "", dir);
        EngineFacade.getInstance().setFleet(fleet);
    }

    @AfterEach
    void clear() {
        System.clearProperty("live.enabled");
        EngineFacade.getInstance().setFleet(null);
        AccountAccess.resetForTests();
    }

    private void liveOn() {
        System.setProperty("live.enabled", "true");
    }

    @Test
    @DisplayName("GET /api/accounts: the single-account fallback is account A, MM, PRACTICE, FLAT, with the spec's fields")
    void listAccounts() throws Exception {
        mockMvc.perform(get("/api/accounts"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$[0].key").value("A"))
                .andExpect(jsonPath("$[0].strategy").value("MM"))
                .andExpect(jsonPath("$[0].phase").value("EVAL"))
                .andExpect(jsonPath("$[0].path").value("STANDARD"))
                .andExpect(jsonPath("$[0].accountClass").value("PRACTICE"))
                .andExpect(jsonPath("$[0].status").value("FLAT"))
                .andExpect(jsonPath("$[0].payout.winningDays").value(0))
                .andExpect(jsonPath("$[0].payout.note").value(containsString("gross")))
                .andExpect(jsonPath("$[0].position").value(org.hamcrest.Matchers.nullValue()))
                .andExpect(jsonPath("$[0].mllFloor").value(48000.0));
        mockMvc.perform(get("/api/accounts/A")).andExpect(status().isOk()).andExpect(jsonPath("$.key").value("A"));
        mockMvc.perform(get("/api/accounts/Z")).andExpect(status().isNotFound()).andExpect(jsonPath("$.message").value(containsString("no account 'Z'")));
        mockMvc.perform(get("/api/accounts/keys")).andExpect(status().isOk()).andExpect(jsonPath("$.keys[0]").value("A"))
                .andExpect(jsonPath("$.multiAccount").value(false));
    }

    @Test
    @DisplayName("controls keep today's 403 while live.enabled=false")
    void controlsForbiddenWhenLiveOff() throws Exception {
        mockMvc.perform(patch("/api/accounts/A").contentType(MediaType.APPLICATION_JSON).content("{\"paused\":true}"))
                .andExpect(status().isForbidden()).andExpect(jsonPath("$.message").value(LiveTradingDisabledException.MESSAGE));
        mockMvc.perform(post("/api/accounts/A/flatten")).andExpect(status().isForbidden());
        mockMvc.perform(post("/api/accounts/A/payout-taken").contentType(MediaType.APPLICATION_JSON).content("{\"amount\":100}")).andExpect(status().isForbidden());
        mockMvc.perform(post("/api/hedge/acknowledge")).andExpect(status().isForbidden());
        mockMvc.perform(patch("/api/fleet/access").contentType(MediaType.APPLICATION_JSON).content("{\"policy\":\"PRACTICE\"}")).andExpect(status().isForbidden());
        // reads always answer
        mockMvc.perform(get("/api/hedge/status")).andExpect(status().isOk());
        // the strategy feed is optional: 404 without a running fleet engine, and the dashboard falls back (DASHBOARD.md deviation 1)
        mockMvc.perform(get("/api/strategies/today")).andExpect(status().isNotFound()).andExpect(jsonPath("$.reason").value(containsString("fleet engine")));
        mockMvc.perform(get("/api/changes")).andExpect(status().isOk()).andExpect(jsonPath("$.count").value(0));
        mockMvc.perform(get("/api/fleet/access")).andExpect(status().isOk()).andExpect(jsonPath("$.policy").value("PRACTICE"));
    }

    @Test
    @DisplayName("PATCH: pause is accepted, an unknown value is 400, a strategy change on a non-flat account is 409 (invariant 3)")
    void patchAccount() throws Exception {
        liveOn();
        mockMvc.perform(patch("/api/accounts/A").contentType(MediaType.APPLICATION_JSON).content("{\"paused\":true}"))
                .andExpect(status().isOk()).andExpect(jsonPath("$.paused").value(true)).andExpect(jsonPath("$.status").value("PAUSED"));
        mockMvc.perform(patch("/api/accounts/A").contentType(MediaType.APPLICATION_JSON).content("{\"strategy\":\"SCALPER\"}"))
                .andExpect(status().isBadRequest()).andExpect(jsonPath("$.message").value(containsString("strategy='SCALPER'")));
        mockMvc.perform(patch("/api/accounts/A").contentType(MediaType.APPLICATION_JSON).content("{}"))
                .andExpect(status().isBadRequest());
        mockMvc.perform(patch("/api/accounts/A").contentType(MediaType.APPLICATION_JSON).content("{\"accountClass\":\"XFA\",\"path\":\"CONSISTENCY\"}"))
                .andExpect(status().isOk()).andExpect(jsonPath("$.accountClass").value("XFA")).andExpect(jsonPath("$.path").value("CONSISTENCY"));

        List<String> flattened = new ArrayList<>();
        fleet.bind("A", new AccountFeed() {
            @Override public double balance() { return 50_300; }
            @Override public AccountView.PositionView position() { return new AccountView.PositionView("MNQ", Side.LONG, 5, 20_000, Instant.EPOCH); }
            @Override public void flatten(String reason) { flattened.add(reason); }
        });
        mockMvc.perform(patch("/api/accounts/A").contentType(MediaType.APPLICATION_JSON).content("{\"strategy\":\"TSS\"}"))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.reason").value(containsString("must be flat")))
                .andExpect(jsonPath("$.reason").value(containsString("LONG 5 MNQ open")));
        mockMvc.perform(patch("/api/accounts/A").contentType(MediaType.APPLICATION_JSON).content("{\"phase\":\"FUNDED\"}"))
                .andExpect(status().isConflict());
        mockMvc.perform(get("/api/accounts/A")).andExpect(jsonPath("$.strategy").value("MM")).andExpect(jsonPath("$.balance").value(50300.0))
                .andExpect(jsonPath("$.position.side").value("LONG"));

        mockMvc.perform(post("/api/accounts/A/flatten").param("reason", "test")).andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("FLATTENING"));
        assertThat(flattened).containsExactly("test");
        mockMvc.perform(post("/api/accounts/B/flatten")).andExpect(status().isNotFound());

        mockMvc.perform(get("/api/changes").param("limit", "10")).andExpect(status().isOk())
                .andExpect(jsonPath("$.changes[0].field").value("flatten"))
                .andExpect(jsonPath("$.changes[0].after.flatten").value("test"))
                .andExpect(jsonPath("$.changes[1].field").value("accountClass"))
                .andExpect(jsonPath("$.changes[1].before.accountClass").value("PRACTICE"))
                .andExpect(jsonPath("$.changes[2].field").value("path"))
                .andExpect(jsonPath("$.changes[3].field").value("paused"))
                .andExpect(jsonPath("$.changes[3].who").value("dashboard"));
    }

    @Test
    @DisplayName("POST payout-taken resets the tracker; flatten of an account that is not running is 409")
    void payoutAndFlatten() throws Exception {
        liveOn();
        mockMvc.perform(post("/api/accounts/A/flatten")).andExpect(status().isConflict()).andExpect(jsonPath("$.message").value(containsString("not running")));
        mockMvc.perform(post("/api/accounts/A/payout-taken").contentType(MediaType.APPLICATION_JSON).content("{\"amount\":\"abc\"}"))
                .andExpect(status().isBadRequest());
        mockMvc.perform(post("/api/accounts/A/payout-taken").contentType(MediaType.APPLICATION_JSON).content("{\"amount\":500}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.payout.lastPayoutAmount").value(500.0))
                .andExpect(jsonPath("$.payout.mllLocked").value(true))
                .andExpect(jsonPath("$.account.key").value("A"));
    }

    @Test
    @DisplayName("hedge: status is stale before a reconcile, events list, acknowledge resumes")
    void hedge() throws Exception {
        mockMvc.perform(get("/api/hedge/status")).andExpect(status().isOk())
                .andExpect(jsonPath("$.stale").value(true))
                .andExpect(jsonPath("$.detected").value(false))
                .andExpect(jsonPath("$.pausedForHedge").value(false))
                .andExpect(jsonPath("$.settings.groups[0][0]").value("MNQ"))
                .andExpect(jsonPath("$.settings.groups[1][1]").value("MES"))
                .andExpect(jsonPath("$.settings.groupsText").value("MNQ,NQ;ES,MES"))
                .andExpect(jsonPath("$.settings.reconcileSeconds").value(30));
        fleet.interlock().check("A", "MNQ", Side.LONG);
        mockMvc.perform(get("/api/hedge/events").param("limit", "5")).andExpect(status().isOk())
                .andExpect(jsonPath("$.count").value(1))
                .andExpect(jsonPath("$.events[0].kind").value("STALE"))
                .andExpect(jsonPath("$.events[0].account").value("A"));
        liveOn();
        mockMvc.perform(post("/api/hedge/acknowledge").param("who", "bryan")).andExpect(status().isOk())
                .andExpect(jsonPath("$.pausedForHedge").value(false))
                .andExpect(jsonPath("$.lastEvent.kind").value("ACK"));
    }

    @Test
    @DisplayName("fleet access: widening needs the typed account name, narrowing does not")
    void access() throws Exception {
        liveOn();
        mockMvc.perform(patch("/api/fleet/access").contentType(MediaType.APPLICATION_JSON).content("{\"policy\":\"SIMULATED\"}"))
                .andExpect(status().isBadRequest()).andExpect(jsonPath("$.message").value(containsString("confirmAccountName")));
        mockMvc.perform(patch("/api/fleet/access").contentType(MediaType.APPLICATION_JSON).content("{\"policy\":\"LIVE\"}"))
                .andExpect(status().isBadRequest());
        mockMvc.perform(patch("/api/fleet/access").contentType(MediaType.APPLICATION_JSON).content("{\"policy\":\"PRACTICE\"}"))
                .andExpect(status().isOk()).andExpect(jsonPath("$.policy").value("PRACTICE")).andExpect(jsonPath("$.effectiveAtRestart").value(false));
        mockMvc.perform(get("/api/fleet/access")).andExpect(jsonPath("$.effectiveNow").value("PRACTICE"));
    }
}
