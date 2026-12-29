package com.topstep.api.controller;

import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PatchMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.util.Map;

import static com.topstep.api.controller.FleetControllerSupport.answer;
import static com.topstep.api.controller.FleetControllerSupport.fleet;
import static com.topstep.api.controller.FleetControllerSupport.liveGate;
import static com.topstep.api.controller.FleetControllerSupport.text;

/**
 * V8 spec section 2.5: {@code GET/PATCH /api/fleet/access} → {@code {policy, effectiveAtRestart, accountsAffected}}.
 * Widening to SIMULATED needs {@code confirmAccountName} (the exact name of a configured account) and takes effect at
 * the next start; narrowing to PRACTICE is immediate. Both are logged. The guard refuses real-money accounts regardless.
 */
@RestController
@RequestMapping("/api/fleet")
public class FleetAccessController {

    @GetMapping("/access")
    public ResponseEntity<Map<String, Object>> get() {
        return answer(() -> fleet().registry().access().toApiMap());
    }

    @PatchMapping("/access")
    public ResponseEntity<Map<String, Object>> set(@RequestBody(required = false) Map<String, Object> body,
                                                   @RequestParam(defaultValue = "dashboard") String who) {
        ResponseEntity<Map<String, Object>> gate = liveGate();
        if (gate != null) return gate;
        return answer(() -> fleet().registry().setAccess(text(body, "policy"), text(body, "confirmAccountName"), who).toApiMap());
    }
}
