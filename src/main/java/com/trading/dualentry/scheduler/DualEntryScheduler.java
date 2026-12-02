package com.trading.dualentry.scheduler;

import com.trading.dualentry.config.DualEntryConfig;
import com.trading.dualentry.domain.DualEntryTrade;
import com.trading.dualentry.exception.DualEntryStrategyException;
import com.trading.dualentry.service.DualEntryCandleService;
import com.trading.dualentry.service.DualEntryTradingService;
import com.trading.momentumstockofday.domain.MomentumCandidate;
import com.trading.momentumstockofday.service.MomentumSelectionService;
import lombok.extern.slf4j.Slf4j;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

import java.time.LocalDate;
import java.time.LocalTime;
import java.time.ZoneId;
import java.util.List;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.concurrent.locks.ReentrantLock;

/**
 * DualEntryScheduler — own, fully isolated scheduler for the Dual Entry
 * strategy, now ORDER BLOCK + VOLUME PROFILE (per explicit user request).
 *
 * OWN state entirely: own candidate list, own active-trade reference,
 * own daily trade counter, own traded-symbols set, own lock. Zero
 * shared mutable state with MomentumScheduler. The ONLY thing reused
 * is MomentumSelectionService.selectCandidates() - stock selection,
 * explicitly "same as momentum" per the request - which is itself a
 * pure, stateless, side-effect-free computation each time it's called
 * (reads live sector/price data, returns a fresh list; keeps no
 * per-caller state), so calling it from two independent schedulers
 * has zero interaction risk between them.
 */
@Component
@Slf4j
public class DualEntryScheduler {

    private final DualEntryConfig config;
    private final MomentumSelectionService selectionService;
    private final DualEntryCandleService candleService;
    private final DualEntryTradingService tradingService;
    private final com.trading.dualentry.repository.DualEntryTradeRepository repository;

    private static final ZoneId IST = ZoneId.of("Asia/Kolkata");
    private final ReentrantLock tickLock = new ReentrantLock();

    private volatile List<MomentumCandidate> todaysCandidates = List.of();

    /** Dashboard read-only accessor - additive, zero effect on scheduling. */
    public List<MomentumCandidate> getTodaysCandidates() { return todaysCandidates; }
    public int getTradesTodayCount() { return tradesToday.get(); }
    public boolean hasActiveTrade() { return activeTrade.get() != null; }
    private final AtomicReference<DualEntryTrade> activeTrade = new AtomicReference<>();
    private final AtomicInteger tradesToday = new AtomicInteger(0);
    private final Set<String> tradedSymbolsToday = ConcurrentHashMap.newKeySet();
    private volatile java.time.LocalDateTime lastScanTime = null;
    private static final long RESCAN_INTERVAL_MINUTES = 15; // matches Momentum's own cadence exactly
    private volatile LocalDate lastResetDate = LocalDate.now(IST);

    public DualEntryScheduler(DualEntryConfig config, MomentumSelectionService selectionService,
                              DualEntryCandleService candleService, DualEntryTradingService tradingService,
                              com.trading.dualentry.repository.DualEntryTradeRepository repository) {
        this.config = config;
        this.selectionService = selectionService;
        this.candleService = candleService;
        this.tradingService = tradingService;
        this.repository = repository;
    }

    /**
     * RESTART RECOVERY (gap found in pre-deploy review): without this, a
     * redeploy/restart mid-day reset the trade counter to 0 and forgot any
     * open position - the position was then never monitored, never
     * trailed and never force-exited at 15:15 (only Zerodha's own MIS
     * auto square-off would close it), and the strategy could exceed its
     * daily cap or re-trade the same stock. Re-arms all three from the
     * database, same pattern Momentum's scheduler already uses.
     */
    @jakarta.annotation.PostConstruct
    public void recoverState() {
        try {
            var todays = repository.findToday();
            tradesToday.set(todays.size());
            todays.forEach(t -> tradedSymbolsToday.add(t.getSymbol()));
            var open = new java.util.ArrayList<>(repository.findActive());
            // FIX (pre-deploy review): a trade still marked ACTIVE from an EARLIER
            // day was an MIS position the broker already auto-squared-off. Resuming
            // it would let the stop-loss check place an "exit" order today, which
            // would OPEN a brand-new opposite position. Close it in the DB only.
            open.removeIf(t -> {
                boolean stale = t.getTradeDate() != null && t.getTradeDate().isBefore(LocalDate.now(IST));
                if (stale) {
                    log.warn("[DUAL-ENTRY-SCHEDULER] {} still marked open from {} - closed in the database only " +
                                    "(broker auto-squared-off the MIS position; no order placed). Verify in Zerodha.",
                            t.getSymbol(), t.getTradeDate());
                    repository.markClosed(t.getTradeId(), null, null, "BROKER_SQUAREOFF_PRIOR_DAY");
                }
                return stale;
            });
            if (!open.isEmpty()) {
                activeTrade.set(open.get(0));
                log.info("[DUAL-ENTRY-SCHEDULER] Restart recovery: resuming OPEN trade {} - {}/{} trades today",
                        open.get(0).getSymbol(), tradesToday.get(), config.getMaxTradesPerDay());
                if (open.size() > 1) {
                    log.warn("[DUAL-ENTRY-SCHEDULER] {} open Dual Entry trades found in the database - only one " +
                                    "can be managed at a time; check the others manually: {}", open.size(),
                            open.stream().map(DualEntryTrade::getSymbol).toList());
                }
            } else if (!todays.isEmpty()) {
                log.info("[DUAL-ENTRY-SCHEDULER] Restart recovery: {}/{} trades already taken today",
                        tradesToday.get(), config.getMaxTradesPerDay());
            }
        } catch (Exception e) {
            log.warn("[DUAL-ENTRY-SCHEDULER] Restart recovery failed (starting fresh): {}", e.getMessage());
        }
    }

    @Scheduled(fixedRate = 30000, scheduler = "dualEntryTaskScheduler")
    public void tick() {
        if (!config.isEnabled()) return;
        if (!tickLock.tryLock()) return;
        try {
            LocalDate today = LocalDate.now(IST);
            if (!today.equals(lastResetDate)) {
                todaysCandidates = List.of();
                activeTrade.set(null);
                tradesToday.set(0);
                tradedSymbolsToday.clear();
                lastScanTime = null;
                lastResetDate = today;
                log.info("[DUAL-ENTRY-SCHEDULER] Daily reset complete");
            }

            LocalTime now = LocalTime.now(IST);
            if (now.isAfter(config.getForceExitTime())) {
                DualEntryTrade active = activeTrade.get();
                if (active != null) {
                    boolean exited = tradingService.exitTrade(active, "FORCE_EXIT_EOD");
                    if (exited) activeTrade.set(null);
                    else log.warn("[DUAL-ENTRY-SCHEDULER] EOD force-exit failed, retrying next cycle");
                }
                return;
            }

            boolean dueForRescan = lastScanTime == null
                    || java.time.Duration.between(lastScanTime, java.time.LocalDateTime.now(IST)).toMinutes()
                    >= RESCAN_INTERVAL_MINUTES;
            if (dueForRescan && !now.isBefore(config.getSelectionTime())) {
                List<MomentumCandidate> fresh = selectionService.selectCandidates();
                lastScanTime = java.time.LocalDateTime.now(IST);
                // Pattern-aware retention: keep candidates that currently have
                // a valid, unbroken order block waiting for a retest, so a
                // rescan never drops a setup that is about to trigger.
                List<MomentumCandidate> kept = todaysCandidates.stream()
                        .filter(c -> !tradedSymbolsToday.contains(c.getSymbol()))
                        .filter(c -> candleService.evaluateOrderBlock(c).zoneFound())
                        .toList();
                java.util.Set<String> keptSymbols = kept.stream()
                        .map(MomentumCandidate::getSymbol).collect(java.util.stream.Collectors.toSet());
                List<MomentumCandidate> merged = new java.util.ArrayList<>(kept);
                for (MomentumCandidate f : fresh) {
                    if (!keptSymbols.contains(f.getSymbol())) merged.add(f);
                }
                todaysCandidates = merged;
                log.info("[DUAL-ENTRY-SCHEDULER] Rescan complete - {} kept, {} total candidate(s)",
                        kept.size(), merged.size());
                return;
            }

            DualEntryTrade active = activeTrade.get();
            if (active != null) {
                DualEntryTrade updated = tradingService.monitorActiveTrade(active);
                activeTrade.set(updated);
                return;
            }

            if (tradesToday.get() >= config.getMaxTradesPerDay()) return;
            if (todaysCandidates.isEmpty()) return;

            for (MomentumCandidate candidate : todaysCandidates) {
                if (tradedSymbolsToday.contains(candidate.getSymbol())) continue;

                var signal = candleService.evaluateOrderBlock(candidate);
                if (!signal.triggered()) continue;

                // One attempt per order block: mark it used BEFORE entering, so a
                // rejected attempt is not retried every 30 seconds on the same candle.
                candleService.markZoneUsed(signal.zoneKey());
                try {
                    DualEntryTrade trade = tradingService.enterOrderBlock(candidate, signal);
                    activeTrade.set(trade);
                    tradesToday.incrementAndGet();
                    tradedSymbolsToday.add(candidate.getSymbol());
                    log.info("[DUAL-ENTRY-SCHEDULER] ORDER BLOCK trade entered: {} - {}",
                            candidate.getSymbol(), signal.note());
                } catch (DualEntryStrategyException e) {
                    log.info("[DUAL-ENTRY-SCHEDULER] Order block entry rejected for {}: {}",
                            candidate.getSymbol(), e.getMessage());
                    continue;
                }
                return;
            }
        } finally {
            tickLock.unlock();
        }
    }
}