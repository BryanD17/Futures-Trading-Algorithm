package com.topstep.api.controller;

import com.topstep.trading.fleet.HedgeEvent;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static com.topstep.api.controller.FleetControllerSupport.answer;
import static com.topstep.api.controller.FleetControllerSupport.fleet;
import static com.topstep.api.controller.FleetControllerSupport.liveGate;

/** V8 spec section 6: the hedge interlock's status, timeline and the Acknowledge button. */
@RestController
@RequestMapping("/api/hedge")
public class HedgeController {

    @GetMapping("/status")
    public ResponseEntity<Map<String, Object>> status() {
        return answer(() -> fleet().interlock().status().toApiMap());
    }

    @GetMapping("/events")
    public ResponseEntity<Map<String, Object>> events(@RequestParam(defaultValue = "100") int limit) {
        return answer(() -> {
            List<Map<String, Object>> rows = new ArrayList<>();
            for (HedgeEvent e : fleet().interlock().events(Math.max(0, Math.min(limit, 500)))) rows.add(e.toApiMap());
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("events", rows);
            m.put("count", rows.size());
            return m;
        });
    }

    /** Clears a HEDGE_DETECTED pause: entries resume on every account. */
    @PostMapping("/acknowledge")
    public ResponseEntity<Map<String, Object>> acknowledge(@RequestParam(defaultValue = "dashboard") String who) {
        ResponseEntity<Map<String, Object>> gate = liveGate();
        if (gate != null) return gate;
        return answer(() -> {
            fleet().interlock().acknowledge(who);
            return fleet().interlock().status().toApiMap();
        });
    }
}
