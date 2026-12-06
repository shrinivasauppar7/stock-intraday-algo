package com.trading.rallyday.controller;

import com.trading.rallyday.config.RallyDayConfig;
import com.trading.rallyday.data.RallyMarketData;
import com.trading.rallyday.domain.RallyModels;
import com.trading.rallyday.domain.RallyModels.Assessment;
import com.trading.rallyday.domain.RallyModels.EntryStatus;
import com.trading.rallyday.domain.RallyModels.QuoteSnap;
import com.trading.rallyday.domain.RallyModels.ScorePart;
import com.trading.rallyday.domain.RallyModels.Side;
import com.trading.rallyday.domain.RallyTrade;
import com.trading.rallyday.engine.RallySelectionService;
import com.trading.rallyday.repository.RallyCapitalRepository;
import com.trading.rallyday.repository.RallyTradeRepository;
import com.trading.rallyday.scheduler.RallyScheduler;
import com.trading.rallyday.trading.RallyTradingService;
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

/** Dashboard API for the Rally of the Day tab. Read-only except the capital setting. */
@RestController
@RequestMapping("/api/rally-day")
public class RallyDayController {

    private static final int TOP_N = 5;

    private final RallyDayConfig cfg;
    private final RallySelectionService selection;
    private final RallyTradingService trading;
    private final RallyScheduler scheduler;
    private final RallyMarketData data;
    private final RallyTradeRepository repo;
    private final RallyCapitalRepository capital;

    public RallyDayController(RallyDayConfig cfg, RallySelectionService selection, RallyTradingService trading,
                              RallyScheduler scheduler, RallyMarketData data, RallyTradeRepository repo,
                              RallyCapitalRepository capital) {
        this.cfg = cfg;
        this.selection = selection;
        this.trading = trading;
        this.scheduler = scheduler;
        this.data = data;
        this.repo = repo;
        this.capital = capital;
    }

    /** Same GET/POST contract as the other strategies' /capital endpoints. */
    @GetMapping("/capital")
    public Map<String, Object> getCapital() {
        return Map.of("capital", capital.getCapital());
    }

    @PostMapping("/capital")
    public Map<String, Object> setCapital(@RequestBody Map<String, Object> body) {
        try {
            BigDecimal c = new BigDecimal(String.valueOf(body.get("capital")));
            if (c.compareTo(BigDecimal.ZERO) <= 0) return Map.of("error", "Capital must be greater than zero");
            capital.setCapital(c);
            return Map.of("capital", c, "message", "Capital updated successfully");
        } catch (Exception e) {
            return Map.of("error", "Invalid capital amount");
        }
    }

    @GetMapping("/status")
    public Map<String, Object> status() {
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("enabled", cfg.isEnabled());
        out.put("capital", capital.getCapital());
        out.put("riskPct", cfg.getRiskPct());
        out.put("pickStart", cfg.getPickStartTime().toString());
        out.put("entryCutoff", cfg.getEntryCutoffTime().toString());
        out.put("forceExit", cfg.getForceExitTime().toString());
        out.put("maxEntriesPerStock", cfg.getMaxEntriesPerStock());
        out.put("dailyLossLimitR", cfg.getDailyLossLimitR());
        out.put("targetR", cfg.getTargetR());
        out.put("minPickScore", cfg.getMinPickScore());
        out.put("minPickLead", cfg.getMinPickLead());
        out.put("totalBookMinRatioLong", cfg.getTotalBookMinRatioLong());
        out.put("totalBookMinRatioShort", cfg.getTotalBookMinRatioShort());

        Map<String, Object> feed = new LinkedHashMap<>();
        feed.put("universe", safeSize(data));
        feed.put("quotes", data.quoteCount());
        feed.put("baselines", data.baselineCount());
        feed.put("lastQuoteAt", str(data.lastQuoteAt()));
        feed.put("lastSelectionAt", str(selection.lastRunAt()));
        feed.put("shortlist", selection.lastShortlistSize());
        feed.put("lastTickAt", str(scheduler.lastTickAt()));
        feed.put("lastError", scheduler.lastError());
        out.put("feed", feed);

        Map<Side, RallySelectionService.Pick> picks = selection.picks();
        Map<Side, RallyTrade> active = scheduler.activeTrades();
        Map<Side, EntryStatus> entry = trading.entryStatus();
        Map<Side, String> notes = scheduler.sideNotes();
        for (Side side : Side.values()) {
            Map<String, Object> s = new LinkedHashMap<>();
            RallySelectionService.Pick p = picks.get(side);
            if (p != null) {
                s.put("pick", Map.of("symbol", p.symbol(), "score", num(p.score()), "lockedAt", str(p.lockedAt()),
                        "reason", p.reason()));
            } else s.put("pick", null);
            List<Map<String, Object>> rank = new ArrayList<>();
            List<Assessment> r = selection.ranking(side);
            for (int i = 0; i < Math.min(TOP_N, r.size()); i++) rank.add(assessment(r.get(i)));
            // make sure the locked pick is visible even if it is outside the top 5
            if (p != null && rank.stream().noneMatch(m -> p.symbol().equals(m.get("symbol")))) {
                r.stream().filter(a -> a.symbol().equals(p.symbol())).findFirst().ifPresent(a -> rank.add(assessment(a)));
            }
            s.put("ranking", rank);
            RallyTrade t = active.get(side);
            s.put("activeTrade", t == null ? null : trade(t, true));
            EntryStatus es = entry.get(side);
            if (es != null) {
                Map<String, Object> e = new LinkedHashMap<>();
                e.put("symbol", es.symbol());
                e.put("at", str(es.at()));
                e.put("gates", es.gates().stream().map(RallyModels::gateMap).toList());
                s.put("entryGates", e);
            } else s.put("entryGates", null);
            s.put("note", notes.get(side));
            out.put(side.name().toLowerCase(), s);
        }

        List<RallyTrade> today = repo.findToday();
        double pnl = 0, r = 0;
        int closed = 0, wins = 0;
        for (RallyTrade t : today) {
            pnl += t.realizedPnl;
            if ("CLOSED".equals(t.status)) { closed++; r += t.rMultiple(); if (t.realizedPnl > 0) wins++; }
        }
        Map<String, Object> sum = new LinkedHashMap<>();
        sum.put("trades", today.size());
        sum.put("closed", closed);
        sum.put("wins", wins);
        sum.put("realizedPnl", num(pnl));
        sum.put("realizedR", num(r));
        out.put("today", sum);
        return out;
    }

    @GetMapping("/trades/today")
    public List<Map<String, Object>> tradesToday() {
        List<Map<String, Object>> out = new ArrayList<>();
        for (RallyTrade t : repo.findToday()) out.add(trade(t, "ACTIVE".equals(t.status)));
        return out;
    }

    // ── mapping helpers (NaN/Infinity never reach JSON) ─────────────

    private Map<String, Object> assessment(Assessment a) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("symbol", a.symbol());
        m.put("movePct", num(a.movePct()));
        m.put("rvol", num(a.rvol()));
        m.put("ltp", num(a.ltp()));
        m.put("score", num(a.score()));
        m.put("allHardPass", a.allHardPass());
        m.put("firstFailure", a.firstFailure());
        m.put("gates", a.gates().stream().map(RallyModels::gateMap).toList());
        List<Map<String, Object>> parts = new ArrayList<>();
        for (ScorePart sp : a.parts()) {
            Map<String, Object> pm = new LinkedHashMap<>();
            pm.put("name", sp.name());
            pm.put("points", num(sp.points()));
            pm.put("weight", num(sp.weight()));
            pm.put("reason", sp.reason());
            parts.add(pm);
        }
        m.put("parts", parts);
        return m;
    }

    private Map<String, Object> trade(RallyTrade t, boolean live) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("symbol", t.symbol);
        m.put("side", t.side);
        m.put("entryNo", t.entryNo);
        m.put("level", t.levelName);
        m.put("levelPrice", num(t.levelPrice));
        m.put("score", num(t.score));
        m.put("entryPrice", num(t.entryPrice));
        m.put("initialStop", num(t.initialStop));
        m.put("stopLoss", num(t.stopLoss));
        m.put("target", num(trading.targetOf(t)));
        m.put("quantity", t.quantity);
        m.put("remainingQty", t.remainingQty);
        m.put("breakevenDone", t.breakevenDone);
        m.put("partialDone", t.partialDone);
        m.put("realizedPnl", num(t.realizedPnl));
        m.put("status", t.status);
        m.put("exitPrice", t.exitPrice > 0 ? num(t.exitPrice) : null);
        m.put("exitReason", t.exitReason);
        m.put("entryTime", t.entryTime == null ? null : t.entryTime.toString());
        m.put("exitTime", t.exitTime == null ? null : t.exitTime.toString());
        m.put("rMultiple", "CLOSED".equals(t.status) ? num(t.rMultiple()) : null);
        if (live) {
            QuoteSnap q = data.quote(t.symbol);
            if (q != null && t.initialRisk > 0) {
                double open = (t.isLong() ? q.ltp() - t.entryPrice : t.entryPrice - q.ltp());
                m.put("ltp", num(q.ltp()));
                m.put("openR", num(open / t.initialRisk));
                m.put("unrealizedPnl", num(open * t.remainingQty));
            }
        }
        return m;
    }

    private static int safeSize(RallyMarketData d) {
        try { return d.universe().size(); } catch (Exception e) { return 0; }
    }

    private static Object num(double v) {
        return Double.isFinite(v) ? Math.round(v * 100) / 100.0 : null;
    }

    private static String str(Instant i) { return i == null ? null : i.toString(); }
}