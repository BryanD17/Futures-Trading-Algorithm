package com.topstep.api.controller;

import com.topstep.trading.fleet.AccountChangeLog;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static com.topstep.api.controller.FleetControllerSupport.answer;
import static com.topstep.api.controller.FleetControllerSupport.fleet;

/** V8 spec section 6: {@code GET /api/changes?limit=} — the account change log, newest first. */
@RestController
@RequestMapping("/api/changes")
public class ChangesController {

    @GetMapping
    public ResponseEntity<Map<String, Object>> changes(@RequestParam(defaultValue = "100") int limit) {
        return answer(() -> {
            List<Map<String, Object>> rows = new ArrayList<>();
            for (AccountChangeLog.Change c : fleet().registry().changes(Math.max(0, Math.min(limit, 500)))) rows.add(c.toApiMap());
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("changes", rows);
            m.put("count", rows.size());
            m.put("file", fleet().registry().changeLog().path().toString());
            return m;
        });
    }
}
