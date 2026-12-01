package com.trading.swing.retest.controller;

import com.trading.swing.retest.config.SwingRetestConfig;
import com.trading.swing.retest.repository.SwingRetestTradeRepository;
import com.trading.swing.retest.scheduler.SwingRetestScheduler;
import com.trading.swing.retest.service.SwingRetestGateStatusService;
import com.trading.swing.retest.service.SwingRetestSignalService;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.math.BigDecimal;

import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Read-only dashboard API for the Swing tab (daily-level retest strategy).
 * Replaces the old /api/swing endpoints. Nothing here places or changes
 * anything - evaluate() only reads candle buffers and cached daily levels.
 */
@RestController
@RequestMapping("/api/swing-retest")
public class SwingRetestController {

    private final SwingRetestConfig config;
    private final SwingRetestScheduler scheduler;
    private final SwingRetestSignalService signalService;
    private final SwingRetestTradeRepository repository;
    private final SwingRetestGateStatusService gateStatus;
    private final com.trading.swing.retest.repository.SwingRetestCapitalRepository capitalRepository;

    public SwingRetestController(SwingRetestConfig config, SwingRetestScheduler scheduler,
                                 SwingRetestSignalService signalService, SwingRetestTradeRepository repository,
                                 SwingRetestGateStatusService gateStatus,
                                 com.trading.swing.retest.repository.SwingRetestCapitalRepository capitalRepository) {
        this.config = config;
        this.scheduler = scheduler;
        this.signalService = signalService;
        this.repository = repository;
        this.gateStatus = gateStatus;
        this.capitalRepository = capitalRepository;
    }

    /** Same GET/POST contract as Momentum's /capital endpoint. */
    @GetMapping("/capital")
    public Map<String, Object> getCapital() {
        return Map.of("capital", capitalRepository.getCapital());
    }

    @PostMapping("/capital")
    public Map<String, Object> setCapital(@RequestBody Map<String, Object> body) {
        try {
            BigDecimal c = new BigDecimal(String.valueOf(body.get("capital")));
            if (c.compareTo(BigDecimal.ZERO) <= 0) return Map.of("error", "Capital must be greater than zero");
            capitalRepository.setCapital(c);
            return Map.of("capital", c, "message", "Capital updated successfully");
        } catch (Exception e) {
            return Map.of("error", "Invalid capital amount");
        }
    }

    @GetMapping("/status")
    public Map<String, Object> status() {
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("enabled", config.isEnabled());
        out.put("capital", capitalRepository.getCapital());
        out.put("maxTradesPerDay", config.getMaxTradesPerDay());
        out.put("maxRetestsPerLevel", config.getMaxRetestsPerLevel());
        out.put("entryCutoff", config.getEntryCutoffTime().toString());
        out.put("forceExit", config.getForceExitTime().toString());
        out.put("tradesToday", scheduler.getTradesToday());
        out.put("hasActiveTrade", scheduler.hasActiveTrade());
        List<Map<String, Object>> list = new ArrayList<>();
        for (var c : scheduler.getCandidates()) {
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("symbol", c.getSymbol());
            m.put("sector", c.getSector());
            m.put("sectorRank", c.getSectorRank());
            m.put("direction", c.getDirection());
            try {
                var sig = signalService.evaluate(c);
                m.put("triggered", sig.triggered());
                m.put("liveLevel", sig.liveLevel());
                m.put("note", sig.note());
            } catch (Exception e) {
                m.put("note", "—");
            }
            try {
                m.put("levels", signalService.levels(c.getSymbol()).stream()
                        .map(l -> Map.of("name", l.name(), "price", Math.round(l.price() * 100) / 100.0)).toList());
            } catch (Exception e) {
                m.put("levels", List.of());
            }
            list.add(m);
        }
        out.put("candidates", list);
        out.put("timestamp", Instant.now().toString());
        return out;
    }

    @GetMapping("/trades/today")
    public List<Map<String, Object>> tradesToday() {
        List<Map<String, Object>> out = new ArrayList<>();
        for (var t : repository.findToday()) {
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("symbol", t.getSymbol());
            m.put("sector", t.getSector());
            m.put("sectorRank", t.getSectorRank());
            m.put("direction", t.getDirection());
            m.put("levelName", t.getLevelName());
            m.put("levelPrice", t.getLevelPrice());
            m.put("retestNo", t.getRetestNo());
            m.put("entryPrice", t.getEntryPrice());
            m.put("initialStop", t.getInitialStop());
            m.put("stopLoss", t.getStopLoss());
            m.put("target", t.getTarget());
            m.put("quantity", t.getQuantity());
            m.put("remainingQty", t.getRemainingQty());
            m.put("partialDone", t.isPartialDone());
            m.put("realizedPnl", t.getRealizedPnl());
            m.put("exitPrice", t.getExitPrice());
            m.put("exitReason", t.getExitReason());
            m.put("status", t.getStatus());
            out.add(m);
        }
        return out;
    }

    @GetMapping("/gate-status")
    public Map<String, Object> gates() {
        Map<String, Object> out = new LinkedHashMap<>();
        Map<String, Object> bySymbol = new LinkedHashMap<>();
        gateStatus.getAllStatus().forEach((sym, gates) -> {
            Map<String, Object> g = new LinkedHashMap<>();
            gates.forEach((name, r) -> {
                Map<String, Object> info = new LinkedHashMap<>();
                info.put("state", r.state().name());
                info.put("reason", r.reason());
                info.put("updatedAt", r.updatedAt().toString());
                g.put(name, info);
            });
            bySymbol.put(sym, g);
        });
        out.put("symbols", bySymbol);
        out.put("gateNames", SwingRetestGateStatusService.GATE_NAMES);
        return out;
    }
}