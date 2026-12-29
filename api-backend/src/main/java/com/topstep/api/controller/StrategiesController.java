package com.topstep.api.controller;

import com.topstep.trading.EngineFacade;
import com.topstep.trading.FleetEngineRunner;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import static com.topstep.api.controller.FleetControllerSupport.error;

/**
 * V8 (docs/v8/DASHBOARD.md deviation 1): {@code GET /api/strategies/today} → {@code StrategyDay[]} for the strategy
 * tiles: per strategy (MM, TSS) the accounts assigned to it, its operating windows, today's decisions and legs (MM
 * decisions per half hour, TSS legs with shadow results and the HEDGE_BLOCK skips). Served by the N-account engine
 * only; <b>404</b> while it is not running, and the dashboard falls back to the account cards' {@code lastDecision}.
 */
@RestController
@RequestMapping("/api/strategies")
public class StrategiesController {

    @GetMapping("/today")
    public ResponseEntity<?> today() {
        FleetEngineRunner fleet = EngineFacade.getInstance().getFleetRunner();
        if (fleet == null || !fleet.isRunning()) {
            return error(HttpStatus.NOT_FOUND, "no fleet engine running: the strategy feed needs accounts.keys and a started LIVE engine");
        }
        try {
            return ResponseEntity.ok(fleet.strategiesToday());
        } catch (RuntimeException e) {
            com.topstep.trading.event.EngineTelemetry.error("StrategiesController", e);
            return error(HttpStatus.INTERNAL_SERVER_ERROR, "Failed: " + e.getMessage());
        }
    }
}
