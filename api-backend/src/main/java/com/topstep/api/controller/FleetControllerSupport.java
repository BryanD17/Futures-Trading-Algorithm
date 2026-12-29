package com.topstep.api.controller;

import com.topstep.trading.EngineFacade;
import com.topstep.trading.LiveTradingDisabledException;
import com.topstep.trading.fleet.AccountRegistry;
import com.topstep.trading.fleet.Fleet;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;

import java.util.LinkedHashMap;
import java.util.Map;

/**
 * V8: the answers every fleet endpoint shares. Control endpoints keep today's rule: <b>403</b> with the reason while
 * {@code live.enabled=false}, <b>409</b> when the engine refuses (not flat, not running, invalid configuration),
 * <b>400</b> for a value the API does not know, <b>404</b> for an unknown account key.
 */
final class FleetControllerSupport {

    private FleetControllerSupport() { }

    static Fleet fleet() {
        return EngineFacade.getInstance().getFleet();
    }

    static ResponseEntity<Map<String, Object>> error(HttpStatus code, String message) {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("status", "ERROR");
        body.put("message", message);
        body.put("reason", message);
        return ResponseEntity.status(code).body(body);
    }

    /** 403 body when LIVE is switched off, else null. */
    static ResponseEntity<Map<String, Object>> liveGate() {
        return LiveTradingDisabledException.isLiveEnabled() ? null : error(HttpStatus.FORBIDDEN, LiveTradingDisabledException.MESSAGE);
    }

    /** Runs a fleet call and maps what it throws to the status codes above. */
    static ResponseEntity<Map<String, Object>> answer(Call call) {
        try {
            return ResponseEntity.ok(call.run());
        } catch (AccountRegistry.NotFlatException e) {
            return error(HttpStatus.CONFLICT, e.getMessage());
        } catch (IllegalArgumentException e) {
            String m = e.getMessage() == null ? "bad request" : e.getMessage();
            return error(m.startsWith("no account '") ? HttpStatus.NOT_FOUND : HttpStatus.BAD_REQUEST, m);
        } catch (IllegalStateException e) {
            return error(HttpStatus.CONFLICT, e.getMessage());
        } catch (Exception e) {
            com.topstep.trading.event.EngineTelemetry.error("FleetController", e);
            return error(HttpStatus.INTERNAL_SERVER_ERROR, "Failed: " + e.getMessage());
        }
    }

    interface Call {
        Map<String, Object> run() throws Exception;
    }

    /** A value of a PATCH body as text, or null when absent. */
    static String text(Map<String, Object> body, String name) {
        if (body == null) return null;
        Object v = body.get(name);
        return v == null ? null : String.valueOf(v).trim();
    }

    /** A boolean of a PATCH body, or null when absent. @throws IllegalArgumentException for anything but true/false */
    static Boolean flag(Map<String, Object> body, String name) {
        String t = text(body, name);
        if (t == null) return null;
        if ("true".equalsIgnoreCase(t)) return Boolean.TRUE;
        if ("false".equalsIgnoreCase(t)) return Boolean.FALSE;
        throw new IllegalArgumentException(name + " must be true or false, not '" + t + "'");
    }

    /** The parse methods of the fleet enums throw IllegalStateException with the key; here that is a 400, not a 409. */
    static <T> T parse(java.util.function.Supplier<T> parser) {
        try {
            return parser.get();
        } catch (IllegalStateException e) {
            throw new IllegalArgumentException(e.getMessage());
        }
    }
}
