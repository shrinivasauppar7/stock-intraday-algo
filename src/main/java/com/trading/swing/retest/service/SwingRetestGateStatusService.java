package com.trading.swing.retest.service;

import org.springframework.stereotype.Service;

import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/**
 * SwingRetestGateStatusService — dashboard visibility for the retest
 * strategy's entry gates. Purely observational: records what
 * SwingRetestTradingService decided, never decides anything itself.
 */
@Service
public class SwingRetestGateStatusService {

    public enum GateState { PASS, FAIL, PENDING }
    public record GateResult(GateState state, String reason, Instant updatedAt) {}

    /** In execution order. */
    public static final String[] GATE_NAMES = {
            "LEVEL_RETEST", "VWAP_SIDE", "STRUCTURAL_RISK", "ROOM_TO_TARGET",
            "POSITION_SIZING", "MARGIN_CHECK", "FRESH_PRICE_CHECK"
    };

    private final Map<String, Map<String, GateResult>> statusBySymbol = new ConcurrentHashMap<>();

    public void record(String symbol, String gate, boolean pass, String reason) {
        statusBySymbol.computeIfAbsent(symbol, k -> new ConcurrentHashMap<>())
                .put(gate, new GateResult(pass ? GateState.PASS : GateState.FAIL, reason, Instant.now()));
    }

    /** Unconditional reset at the start of every attempt, so a gate never
     *  reached this attempt can't show a stale result from an earlier one. */
    public void initGatesPending(String symbol) {
        Map<String, GateResult> gates = statusBySymbol.computeIfAbsent(symbol, k -> new ConcurrentHashMap<>());
        for (String g : GATE_NAMES) gates.put(g, new GateResult(GateState.PENDING, "Not reached this attempt", Instant.now()));
    }

    public Map<String, Map<String, GateResult>> getAllStatus() {
        Map<String, Map<String, GateResult>> out = new LinkedHashMap<>();
        statusBySymbol.forEach((sym, gates) -> {
            Map<String, GateResult> ordered = new LinkedHashMap<>();
            for (String g : GATE_NAMES) if (gates.containsKey(g)) ordered.put(g, gates.get(g));
            out.put(sym, ordered);
        });
        return out;
    }
}