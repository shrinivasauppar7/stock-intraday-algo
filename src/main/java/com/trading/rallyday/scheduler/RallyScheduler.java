package com.trading.rallyday.scheduler;

import com.trading.rallyday.config.RallyDayConfig;
import com.trading.rallyday.data.RallyFlowSampler;
import com.trading.rallyday.data.RallyMarketData;
import com.trading.rallyday.domain.RallyModels.Assessment;
import com.trading.rallyday.domain.RallyModels.EntrySignal;
import com.trading.rallyday.domain.RallyModels.Side;
import com.trading.rallyday.domain.RallyTrade;
import com.trading.rallyday.engine.RallySelectionService;
import com.trading.rallyday.repository.RallyTradeRepository;
import com.trading.rallyday.trading.RallyTradingService;
import com.trading.shared.risk.CrossStrategyPositionRegistry;
import com.trading.swing.service.MarketHolidayChecker;
import jakarta.annotation.PostConstruct;
import jakarta.annotation.PreDestroy;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalTime;
import java.time.ZoneId;
import java.util.EnumMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.locks.ReentrantLock;

/**
 * RallyScheduler - Rally of the Day's own loop on its own thread ("rally-main",
 * every 15 s). Shares no scheduler thread with any other strategy.
 *
 * Each tick:  manage open trades (one LONG slot + one SHORT slot)
 *             -> 15:15 forced exit of everything
 *             -> selection run every selectionIntervalMinutes
 *             -> entries on the locked picks between pickStartTime and entryCutoffTime,
 *                max entries per stock, stop for the day at -dailyLossLimitR.
 */
@Component
public class RallyScheduler {

    private static final Logger log = LoggerFactory.getLogger(RallyScheduler.class);
    private static final ZoneId IST = ZoneId.of("Asia/Kolkata");
    private static final LocalTime SESSION_END = LocalTime.of(15, 30);

    private final RallyDayConfig cfg;
    private final RallySelectionService selection;
    private final RallyTradingService trading;
    private final RallyTradeRepository repo;
    private final RallyMarketData data;
    private final RallyFlowSampler flow;
    private final CrossStrategyPositionRegistry registry;

    private final ReentrantLock tickLock = new ReentrantLock();
    private final Map<Side, RallyTrade> active = new ConcurrentHashMap<>();
    private final Map<Side, String> sideNote = new ConcurrentHashMap<>();
    private volatile Instant lastSelectionAt;
    private volatile Instant lastTickAt;
    private volatile String lastError;
    private volatile LocalDate day = LocalDate.now(IST);
    private ScheduledExecutorService exec;

    public RallyScheduler(RallyDayConfig cfg, RallySelectionService selection, RallyTradingService trading,
                          RallyTradeRepository repo, RallyMarketData data, RallyFlowSampler flow,
                          CrossStrategyPositionRegistry registry) {
        this.cfg = cfg;
        this.selection = selection;
        this.trading = trading;
        this.repo = repo;
        this.data = data;
        this.flow = flow;
        this.registry = registry;
    }

    // ── Dashboard accessors ─────────────────────────────────────────
    public Map<Side, RallyTrade> activeTrades() { return Map.copyOf(active); }
    public Map<Side, String> sideNotes() { return Map.copyOf(sideNote); }
    public Instant lastTickAt() { return lastTickAt; }
    public Instant lastSelectionAt() { return lastSelectionAt; }
    public String lastError() { return lastError; }

    // ── Lifecycle ───────────────────────────────────────────────────

    @PostConstruct
    void init() {
        recoverState();
        exec = Executors.newSingleThreadScheduledExecutor(r -> {
            Thread t = new Thread(r, "rally-main");
            t.setDaemon(true);
            return t;
        });
        exec.scheduleWithFixedDelay(this::tick, 20, 15, TimeUnit.SECONDS);
        log.info("[RALLY] Rally of the Day scheduler started (enabled={}, capital from dashboard, LIVE MIS orders)",
                cfg.isEnabled());
    }

    @PreDestroy
    void stop() { if (exec != null) exec.shutdownNow(); }

    /** Restart recovery: closes prior-day leftovers in the DB only, resumes today's open trades, restores picks. */
    void recoverState() {
        try {
            LocalDate today = LocalDate.now(IST);
            for (RallyTrade t : repo.findActive()) {
                if (t.tradeDate != null && t.tradeDate.isBefore(today)) {
                    log.warn("[RALLY] {} still open from {} - MIS is squared off by the broker at day end, so it is " +
                            "closed in the database only (no order placed). Verify in Zerodha.", t.symbol, t.tradeDate);
                    t.exitReason = "BROKER_SQUAREOFF_PRIOR_DAY";
                    t.status = "CLOSED";
                    repo.close(t);
                    continue;
                }
                Side side = Side.valueOf(t.side);
                if (active.containsKey(side)) {
                    log.error("[RALLY] More than one open {} trade in the database - managing {}, CHECK {} IN ZERODHA",
                            side, active.get(side).symbol, t.symbol);
                    continue;
                }
                active.put(side, t);
                registry.registerPosition(t.symbol, RallySelectionService.STRATEGY);
                log.info("[RALLY] Restart recovery: resuming open {} {} qty={} stop={}", side, t.symbol, t.remainingQty, t.stopLoss);
            }
            // Picks: a side traded today keeps that stock (latest trade per side).
            for (RallyTrade t : repo.findToday()) {
                selection.restorePick(Side.valueOf(t.side), t.symbol, t.score);
                data.track(List.of(t.symbol));
                flow.track(List.of(t.symbol));
            }
        } catch (Exception e) {
            lastError = "Restart recovery failed: " + e.getMessage();
            log.error("[RALLY] Restart recovery failed: {}", e.getMessage());
        }
    }

    // ── Main loop ───────────────────────────────────────────────────

    void tick() {
        if (!tickLock.tryLock()) return;
        try {
            LocalDate today = LocalDate.now(IST);
            if (!today.equals(day)) {
                // A trade can only survive midnight if the app stayed up after a failed EOD exit.
                for (RallyTrade t : active.values()) {
                    log.warn("[RALLY] {} still open at day change - closed in the database only, verify in Zerodha", t.symbol);
                    t.exitReason = "BROKER_SQUAREOFF_PRIOR_DAY";
                    t.status = "CLOSED";
                    try { repo.close(t); } catch (Exception ignored) { }
                    registry.releasePosition(t.symbol, RallySelectionService.STRATEGY);
                }
                active.clear();
                sideNote.clear();
                trading.resetDay();
                lastSelectionAt = null;
                day = today;
            }
            if (MarketHolidayChecker.isMarketClosedToday()) return;
            LocalTime now = LocalTime.now(IST);
            if (now.isBefore(cfg.getMarketOpen()) || now.isAfter(SESSION_END)) return;
            lastTickAt = Instant.now();

            manageOpenTrades(now);              // always, even if disabled mid-day
            if (!cfg.isEnabled() || !now.isBefore(cfg.getForceExitTime())) return;

            // No new decisions on stale prices (quote feed stuck or API failing).
            Instant lq = data.lastQuoteAt();
            if (lq == null || lq.isBefore(Instant.now().minusSeconds(180))) {
                for (Side s : Side.values()) if (!active.containsKey(s))
                    sideNote.put(s, "Waiting for fresh quotes (last " + (lq == null ? "never" : lq) + ") - no new entries");
                return;
            }
            if (lastSelectionAt == null
                    || Instant.now().isAfter(lastSelectionAt.plusSeconds(cfg.getSelectionIntervalMinutes() * 60L))) {
                if (data.quoteCount() > 0) {
                    selection.run(this::entriesToday);
                    lastSelectionAt = Instant.now();
                }
            }
            if (!now.isBefore(cfg.getPickStartTime()) && now.isBefore(cfg.getEntryCutoffTime())) {
                tryEntries();
            } else if (!now.isBefore(cfg.getEntryCutoffTime())) {
                for (Side s : Side.values()) if (!active.containsKey(s)) sideNote.put(s, "Entry cut-off " + cfg.getEntryCutoffTime() + " passed");
            }
            lastError = null;
        } catch (Exception e) {
            lastError = e.getMessage();
            log.error("[RALLY] Tick failed (next tick retries): {}", e.getMessage(), e);
        } finally {
            tickLock.unlock();
        }
    }

    private void manageOpenTrades(LocalTime now) {
        for (Side side : Side.values()) {
            RallyTrade t = active.get(side);
            if (t == null) continue;
            boolean closed = !now.isBefore(cfg.getForceExitTime())
                    ? trading.exitAll(t, "EOD_EXIT")
                    : trading.manage(t);
            if (closed) {
                active.remove(side);
                sideNote.put(side, String.format("Last trade %s closed: %s (%.2fR)", t.symbol, t.exitReason, t.rMultiple()));
            }
        }
    }

    int entriesToday(String symbol) {
        int n = 0;
        for (RallyTrade t : repo.findToday()) if (t.symbol.equals(symbol)) n++;
        return n;
    }

    double realisedRToday() {
        double r = 0;
        for (RallyTrade t : repo.findToday()) if ("CLOSED".equals(t.status)) r += t.rMultiple();
        return r;
    }

    private void tryEntries() {
        double dayR = realisedRToday();
        if (dayR <= -cfg.getDailyLossLimitR()) {
            for (Side s : Side.values()) if (!active.containsKey(s))
                sideNote.put(s, String.format("Daily loss limit reached (%.2fR) - no more entries today", dayR));
            return;
        }
        Map<Side, RallySelectionService.Pick> picks = selection.picks();
        for (Side side : Side.values()) {
            if (active.containsKey(side)) { sideNote.remove(side); continue; }
            RallySelectionService.Pick p = picks.get(side);
            if (p == null) { sideNote.put(side, "No stock qualifies as the " + side + " rally of the day yet"); continue; }
            String holder = registry.getCurrentHoldings().get(p.symbol().toUpperCase());
            if (holder != null && !RallySelectionService.STRATEGY.equals(holder)) {
                sideNote.put(side, p.symbol() + " is held by " + holder + " - waiting");
                continue;
            }
            int n = entriesToday(p.symbol());
            if (n >= cfg.getMaxEntriesPerStock()) {
                sideNote.put(side, p.symbol() + ": all " + cfg.getMaxEntriesPerStock() + " entries used today");
                continue;
            }
            Assessment a = selection.ranking(side).stream().filter(x -> x.symbol().equals(p.symbol())).findFirst()
                    .orElseGet(() -> selection.reassess(p.symbol(), side));
            if (a == null || !a.allHardPass()) {
                sideNote.put(side, p.symbol() + ": waiting - currently fails " + (a == null ? "data" : a.firstFailure()));
                continue;
            }
            EntrySignal sig = trading.findEntry(p.symbol(), side, a);
            if (sig == null) { sideNote.put(side, p.symbol() + ": waiting for a pullback with absorption + delta flip"); continue; }
            RallyTrade t = trading.enter(p.symbol(), side, a, sig, n + 1);
            if (t != null) {
                active.put(side, t);
                sideNote.remove(side);
            } else {
                sideNote.put(side, p.symbol() + ": signal at " + sig.levelName() + " rejected by an entry gate (see entry gates)");
            }
        }
    }
}