package com.trading.swing.retest.scheduler;

import com.trading.momentumstockofday.domain.MomentumCandidate;
import com.trading.momentumstockofday.service.MomentumSelectionService;
import com.trading.swing.retest.config.SwingRetestConfig;
import com.trading.swing.retest.domain.SwingRetestTrade;
import com.trading.swing.retest.repository.SwingRetestTradeRepository;
import com.trading.swing.retest.service.SwingRetestException;
import com.trading.swing.retest.service.SwingRetestSignalService;
import com.trading.swing.retest.service.SwingRetestTradingService;
import com.trading.swing.service.MarketHolidayChecker;
import jakarta.annotation.PostConstruct;
import lombok.extern.slf4j.Slf4j;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

import java.time.Duration;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.LocalTime;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.concurrent.locks.ReentrantLock;
import java.util.stream.Collectors;

/**
 * SwingRetestScheduler — the intraday daily-level retest strategy's own
 * scheduler. Replaces the old Manual Swing and Auto Swing schedulers and
 * runs on the same dedicated "manualSwingTaskScheduler" thread they used
 * (that bean is kept so no other strategy's scheduling changes).
 *
 * Stock selection = MomentumSelectionService.selectCandidates(), exactly
 * Momentum's (stateless call; Momentum is not affected). First scan at
 * 9:25, rescan every 15 minutes, keeping stocks that still have a live
 * flipped level. One open trade at a time, up to maxTradesPerDay, no new
 * entries after entryCutoffTime, everything closed at forceExitTime.
 */
@Component
@Slf4j
public class SwingRetestScheduler {

    private static final ZoneId IST = ZoneId.of("Asia/Kolkata");
    private static final int MAX_TRADES_PER_SYMBOL = 2;

    private final SwingRetestConfig config;
    private final MomentumSelectionService selectionService;
    private final SwingRetestSignalService signalService;
    private final SwingRetestTradingService tradingService;
    private final SwingRetestTradeRepository repository;
    // FIX 1 (same-stock overlap): read-only use of the shared registry to skip
    // a stock another strategy (Momentum, Dual Entry, AI...) currently holds.
    private final com.trading.shared.risk.CrossStrategyPositionRegistry positionRegistry;
    private final Set<String> overlapLoggedToday = ConcurrentHashMap.newKeySet();

    private final ReentrantLock tickLock = new ReentrantLock();
    private final AtomicReference<SwingRetestTrade> activeTrade = new AtomicReference<>();
    private final AtomicInteger tradesToday = new AtomicInteger(0);
    private final Map<String, Integer> tradesBySymbol = new ConcurrentHashMap<>();
    private volatile List<MomentumCandidate> candidates = List.of();
    private volatile LocalDateTime lastScanTime = null;
    private volatile LocalDate lastResetDate = LocalDate.now(IST);

    public SwingRetestScheduler(SwingRetestConfig config, MomentumSelectionService selectionService,
                                SwingRetestSignalService signalService, SwingRetestTradingService tradingService,
                                SwingRetestTradeRepository repository,
                                com.trading.shared.risk.CrossStrategyPositionRegistry positionRegistry) {
        this.config = config;
        this.selectionService = selectionService;
        this.signalService = signalService;
        this.tradingService = tradingService;
        this.repository = repository;
        this.positionRegistry = positionRegistry;
    }

    // Dashboard accessors (read-only)
    public List<MomentumCandidate> getCandidates() { return candidates; }
    public int getTradesToday() { return tradesToday.get(); }
    public boolean hasActiveTrade() { return activeTrade.get() != null; }

    /** Restart recovery: re-arm the counters and resume any open trade from the database. */
    @PostConstruct
    public void recoverState() {
        try {
            var todays = repository.findToday();
            tradesToday.set(todays.size());
            todays.forEach(t -> tradesBySymbol.merge(t.getSymbol(), 1, Integer::sum));
            var open = new ArrayList<>(repository.findActive());
            open.removeIf(t -> {
                boolean stale = t.getTradeDate() != null && t.getTradeDate().isBefore(LocalDate.now(IST));
                if (stale) closeStale(t);
                return stale;
            });
            if (!open.isEmpty()) {
                activeTrade.set(open.get(0));
                positionRegistry.registerPosition(open.get(0).getSymbol(), "SWING_RETEST");
                log.info("[SWING-RETEST] Restart recovery: resuming OPEN trade {} - {}/{} trades today",
                        open.get(0).getSymbol(), tradesToday.get(), config.getMaxTradesPerDay());
                if (open.size() > 1) {
                    log.warn("[SWING-RETEST] {} open trades in the database - only one is managed, check the rest manually: {}",
                            open.size(), open.stream().map(SwingRetestTrade::getSymbol).toList());
                }
            }
        } catch (Exception e) {
            log.warn("[SWING-RETEST] Restart recovery failed (starting fresh): {}", e.getMessage());
        }
    }

    private void closeStale(SwingRetestTrade t) {
        log.warn("[SWING-RETEST] {} was still marked open from {} - an MIS position is auto-squared-off by the " +
                        "broker at day end, so it is closed in the database only (no order placed). Verify in Zerodha.",
                t.getSymbol(), t.getTradeDate());
        repository.markClosed(t.getTradeId(), null, "BROKER_SQUAREOFF_PRIOR_DAY",
                t.getRealizedPnl() == null ? java.math.BigDecimal.ZERO : t.getRealizedPnl());
    }

    @Scheduled(fixedRate = 30_000, scheduler = "manualSwingTaskScheduler")
    public void tick() {
        if (!config.isEnabled() || MarketHolidayChecker.isMarketClosedToday()) return;
        if (!tickLock.tryLock()) return;
        try {
            tickInternal();
        } catch (Exception e) {
            log.error("[SWING-RETEST] Tick failed (next tick retries): {}", e.getMessage(), e);
        } finally {
            tickLock.unlock();
        }
    }

    private void tickInternal() {
        LocalDate today = LocalDate.now(IST);
        if (!today.equals(lastResetDate)) {
            candidates = List.of();
            tradesToday.set(0);
            tradesBySymbol.clear();
            overlapLoggedToday.clear();
            lastScanTime = null;
            lastResetDate = today;
        }

        LocalTime now = LocalTime.now(IST);

        // A trade left open from an EARLIER day was an MIS position, which Zerodha
        // auto-squares off around 15:20 - placing an exit order now would OPEN a
        // new opposite position. Close it in the database only.
        SwingRetestTrade active = activeTrade.get();
        if (active != null && active.getTradeDate() != null && active.getTradeDate().isBefore(today)) {
            closeStale(active);
            activeTrade.set(null);
            active = null;
        }

        // Mandatory intraday exit (retried every tick until it succeeds).
        if (!now.isBefore(config.getForceExitTime())) {
            if (active != null && tradingService.exitRemaining(active, "FORCE_EXIT_EOD")) activeTrade.set(null);
            return;
        }

        // Manage the open trade every tick.
        active = activeTrade.get();
        if (active != null) {
            activeTrade.set(tradingService.monitor(active));
        }

        // Selection / rescan (watchlist only - never touches an open trade).
        if (!now.isBefore(config.getSelectionTime())) {
            boolean due = lastScanTime == null || Duration.between(lastScanTime, LocalDateTime.now(IST)).toMinutes()
                    >= config.getRescanIntervalMinutes();
            if (due) {
                List<MomentumCandidate> fresh = selectionService.selectCandidates();
                lastScanTime = LocalDateTime.now(IST);
                List<MomentumCandidate> kept = candidates.stream()
                        .filter(c -> signalService.evaluate(c).liveLevel())
                        .toList();
                Set<String> keptSymbols = kept.stream().map(MomentumCandidate::getSymbol).collect(Collectors.toSet());
                List<MomentumCandidate> merged = new ArrayList<>(kept);
                fresh.stream().filter(f -> !keptSymbols.contains(f.getSymbol())).forEach(merged::add);
                candidates = merged;
                log.info("[SWING-RETEST] Scan complete - {} kept with a live level, {} total", kept.size(), merged.size());
                return;
            }
        }

        if (activeTrade.get() != null) return;                        // one trade at a time
        if (tradesToday.get() >= config.getMaxTradesPerDay()) return;
        if (now.isBefore(config.getSelectionTime()) || !now.isBefore(config.getEntryCutoffTime())) return;

        for (MomentumCandidate c : candidates) {
            if (tradesBySymbol.getOrDefault(c.getSymbol(), 0) >= MAX_TRADES_PER_SYMBOL) continue;

            // FIX 1: never stack a second position on a stock another strategy already holds.
            String holder = positionRegistry.getCurrentHoldings().get(c.getSymbol().toUpperCase());
            if (holder != null && !"SWING_RETEST".equals(holder)) {
                if (overlapLoggedToday.add(c.getSymbol() + "|" + holder)) {
                    log.info("[SWING-RETEST] Skipping {} - already held by {} (avoids double exposure on one stock)",
                            c.getSymbol(), holder);
                }
                continue;
            }
            var sig = signalService.evaluate(c);
            if (!sig.triggered()) continue;

            signalService.markAttempted(sig.key()); // one attempt per retest, even if a gate rejects it
            try {
                SwingRetestTrade trade = tradingService.enter(c, sig);
                activeTrade.set(trade);
                tradesToday.incrementAndGet();
                tradesBySymbol.merge(c.getSymbol(), 1, Integer::sum);
                log.info("[SWING-RETEST] TRADE: {} - {}", c.getSymbol(), sig.note());
                return;
            } catch (SwingRetestException e) {
                log.info("[SWING-RETEST] Entry rejected for {}: {}", c.getSymbol(), e.getMessage());
            }
        }
    }
}