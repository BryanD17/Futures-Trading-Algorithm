package com.topstep.api.controller;

import com.topstep.trading.fleet.AccountClass;
import com.topstep.trading.fleet.AccountRegistry;
import com.topstep.trading.fleet.AccountView;
import com.topstep.trading.fleet.Fleet;
import com.topstep.trading.fleet.PayoutPath;
import com.topstep.trading.fleet.StrategyKind;
import com.topstep.trading.risk.PhaseTracker;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PatchMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static com.topstep.api.controller.FleetControllerSupport.answer;
import static com.topstep.api.controller.FleetControllerSupport.error;
import static com.topstep.api.controller.FleetControllerSupport.flag;
import static com.topstep.api.controller.FleetControllerSupport.fleet;
import static com.topstep.api.controller.FleetControllerSupport.liveGate;
import static com.topstep.api.controller.FleetControllerSupport.parse;
import static com.topstep.api.controller.FleetControllerSupport.text;

/**
 * V8 spec section 6: {@code /api/accounts}. Reads answer always; the controls (PATCH, flatten, payout-taken) keep
 * today's 403 while {@code live.enabled=false} and 409 when the engine refuses (an account that is not flat, an
 * account that is not running).
 */
@RestController
@RequestMapping("/api/accounts")
public class AccountsController {

    @GetMapping
    public ResponseEntity<?> list() {
        try {
            return ResponseEntity.ok(fleet().viewsAsApi());
        } catch (IllegalStateException e) {
            return error(HttpStatus.CONFLICT, e.getMessage());
        }
    }

    @GetMapping("/{key}")
    public ResponseEntity<Map<String, Object>> one(@PathVariable String key) {
        return answer(() -> fleet().view(key).toApiMap());
    }

    /** {@code {strategy?, phase?, path?, accountClass?, enabled?, paused?}} → the account, or 409 when not flat. */
    @PatchMapping("/{key}")
    public ResponseEntity<Map<String, Object>> patch(@PathVariable String key, @RequestBody(required = false) Map<String, Object> body,
                                                     @RequestParam(defaultValue = "dashboard") String who) {
        ResponseEntity<Map<String, Object>> gate = liveGate();
        if (gate != null) return gate;
        return answer(() -> {
            AccountRegistry.Patch patch = new AccountRegistry.Patch(
                    text(body, "strategy") == null ? null : parse(() -> StrategyKind.parse("strategy", text(body, "strategy"))),
                    text(body, "phase") == null ? null : parse(() -> PhaseTracker.Phase.parse("phase", text(body, "phase"))),
                    text(body, "path") == null ? null : parse(() -> PayoutPath.parse("path", text(body, "path"))),
                    text(body, "accountClass") == null ? null : parse(() -> AccountClass.parse("accountClass", text(body, "accountClass"))),
                    flag(body, "enabled"), flag(body, "paused"));
            if (patch.isEmpty()) throw new IllegalArgumentException("nothing to change: give strategy, phase, path, accountClass, enabled or paused");
            AccountView v = fleet().patch(key, patch, who);
            return v.toApiMap();
        });
    }

    /** Closes the account's position and cancels its orders. */
    @PostMapping("/{key}/flatten")
    public ResponseEntity<Map<String, Object>> flatten(@PathVariable String key, @RequestParam(defaultValue = "Manual flatten request") String reason) {
        ResponseEntity<Map<String, Object>> gate = liveGate();
        if (gate != null) return gate;
        return answer(() -> {
            fleet().flatten(key, reason);
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("status", "FLATTENING");
            m.put("key", key);
            m.put("reason", reason);
            return m;
        });
    }

    /** {@code {amount}}: the operator took a payout; the tracker resets and the MLL floor goes to $0. */
    @PostMapping("/{key}/payout-taken")
    public ResponseEntity<Map<String, Object>> payoutTaken(@PathVariable String key, @RequestBody(required = false) Map<String, Object> body,
                                                           @RequestParam(defaultValue = "dashboard") String who) {
        ResponseEntity<Map<String, Object>> gate = liveGate();
        if (gate != null) return gate;
        return answer(() -> {
            String raw = text(body, "amount");
            double amount;
            try {
                amount = raw == null ? Double.NaN : Double.parseDouble(raw);
            } catch (NumberFormatException e) {
                amount = Double.NaN;
            }
            if (!(amount >= 0)) throw new IllegalArgumentException("amount must be a number >= 0");
            Fleet f = fleet();
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("status", "OK");
            m.put("key", key);
            m.put("payout", f.payoutTaken(key, amount, who).toApiMap());
            m.put("account", f.view(key).toApiMap());
            return m;
        });
    }

    /** Convenience for the dashboard: the keys only. */
    @GetMapping("/keys")
    public ResponseEntity<?> keys() {
        try {
            List<String> keys = fleet().registry().keys();
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("keys", keys);
            m.put("multiAccount", fleet().registry().isMultiAccount());
            return ResponseEntity.ok(m);
        } catch (IllegalStateException e) {
            return error(HttpStatus.CONFLICT, e.getMessage());
        }
    }
}
