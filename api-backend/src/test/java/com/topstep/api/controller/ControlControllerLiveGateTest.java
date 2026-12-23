package com.topstep.api.controller;

import com.topstep.trading.LiveTradingDisabledException;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.autoconfigure.web.servlet.WebMvcTest;
import org.springframework.test.web.servlet.MockMvc;

import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/** V7: with live.enabled=false every LIVE control answers 403 with the reason. */
@WebMvcTest(controllers = ControlController.class)
@AutoConfigureMockMvc
@DisplayName("ControlController LIVE gate (V7)")
class ControlControllerLiveGateTest {

    @Autowired
    MockMvc mockMvc;

    @Test
    @DisplayName("POST /api/control/start?mode=LIVE -> 403 + how to enable it")
    void startLiveForbidden() throws Exception {
        mockMvc.perform(post("/api/control/start").param("mode", "LIVE"))
                .andExpect(status().isForbidden())
                .andExpect(jsonPath("$.status").value("ERROR"))
                .andExpect(jsonPath("$.message").value(LiveTradingDisabledException.MESSAGE));
    }

    @Test
    @DisplayName("POST /api/control/killswitch and /flatten -> 403")
    void liveOnlyControlsForbidden() throws Exception {
        mockMvc.perform(post("/api/control/killswitch"))
                .andExpect(status().isForbidden())
                .andExpect(jsonPath("$.message").value(LiveTradingDisabledException.MESSAGE));
        mockMvc.perform(post("/api/control/flatten"))
                .andExpect(status().isForbidden())
                .andExpect(jsonPath("$.message").value(LiveTradingDisabledException.MESSAGE));
    }

    @AfterEach
    void clear() {
        System.clearProperty("live.enabled");
    }

    @Test
    @DisplayName("enabled but nothing running: kill switch and flatten -> 409 with the reason")
    void liveOnlyControlsConflictWhenNotRunning() throws Exception {
        System.setProperty("live.enabled", "true");
        mockMvc.perform(post("/api/control/killswitch"))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.message").value("Kill switch only available in LIVE mode"));
        mockMvc.perform(post("/api/control/flatten"))
                .andExpect(status().isConflict());
    }

    @Test
    @DisplayName("GET /api/control/status reports the real mode and the gate")
    void statusReportsGate() throws Exception {
        mockMvc.perform(get("/api/control/status"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.liveEnabled").value(false));
        System.setProperty("live.enabled", "true");
        mockMvc.perform(get("/api/control/status"))
                .andExpect(jsonPath("$.liveEnabled").value(true));
    }
}
