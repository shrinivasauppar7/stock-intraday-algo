package com.trading.rallyday.data;

import com.trading.events.TickReceivedEvent;
import com.trading.marketdata.service.MarketDataService;
import com.trading.rallyday.config.RallyDayConfig;
import jakarta.annotation.PostConstruct;
import jakarta.annotation.PreDestroy;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.context.event.EventListener;
import org.springframework.stereotype.Service;

import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.time.temporal.ChronoUnit;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Deque;
import java.util.List;
import java.util.Map;
import java.util.NavigableMap;
import java.util.Set;
import java.util.TreeMap;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;

/**
 * RallyFlowSampler - 1-minute ORDER FLOW and ORDER BOOK samples for the
 * tracked symbols, on its own daemon thread (every 5 seconds).
 *
 *  - Order flow: MarketDataService already classifies each tick's volume as
 *    aggressive buy or sell and keeps ~60 one-second samples. Each FINALISED
 *    sample is folded once into 1-minute buckets (buy, sell, high, low, close).
 *  - Order book: the WHOLE-BOOK total buy quantity vs total sell quantity
 *    (Kite tick fields totalBuyQuantity / totalSellQuantity - the "Total"
 *    row in Kite's market depth), sampled every 5s; the last 5 minutes are
 *    kept for persistence checks. The top-5 levels are no longer used.
 *
 * Read-only use of MarketDataService. Own copy of the logic (not shared with
 * the Swing strategy) so the two strategies stay fully independent.
 */
@Service
public class RallyFlowSampler {

    private static final Logger log = LoggerFactory.getLogger(RallyFlowSampler.class);
    private static final ZoneId IST = ZoneId.of("Asia/Kolkata");
    private static final long FINALISED_AFTER_MS = 1500;
    private static final int MAX_MINUTES = 400;
    private static final long BOOK_WINDOW_MS = 5 * 60_000;
    private static final long TOTALS_STALE_MS = 60_000;       // ignore totals older than this

    private final MarketDataService marketData;
    private final RallyDayConfig config;

    public static final class Minute {
        public long buy, sell;
        public double high = Double.NEGATIVE_INFINITY, low = Double.POSITIVE_INFINITY, close;
        public long volume() { return buy + sell; }
        public long delta() { return buy - sell; }
        Minute copy() { Minute m = new Minute(); m.buy = buy; m.sell = sell; m.high = high; m.low = low; m.close = close; return m; }
    }

    /** One order-book sample: TOTAL buy (bid) quantity and TOTAL sell (ask) quantity of the whole book. */
    public record BookSample(Instant at, long bidQty, long askQty) {}

    /** Result of the absorption + delta-flip check at a level. */
    public record FlowCheck(boolean absorption, String absorptionNote, boolean flip, String flipNote) {}

    private final Map<String, NavigableMap<LocalDateTime, Minute>> minutes = new ConcurrentHashMap<>();
    private final Map<String, Instant> lastFolded = new ConcurrentHashMap<>();
    private final Map<String, Deque<BookSample>> book = new ConcurrentHashMap<>();
    /** Latest whole-book totals per tracked symbol from the tick stream: {totalBuy, totalSell, epochMillis}. */
    private final Map<String, long[]> latestTotals = new ConcurrentHashMap<>();
    private final Set<String> tracked = ConcurrentHashMap.newKeySet();
    private volatile LocalDate day = LocalDate.now(IST);
    private ScheduledExecutorService exec;

    public RallyFlowSampler(MarketDataService marketData, RallyDayConfig config) {
        this.marketData = marketData;
        this.config = config;
    }

    @PostConstruct
    void start() {
        exec = Executors.newSingleThreadScheduledExecutor(r -> {
            Thread t = new Thread(r, "rally-flow");
            t.setDaemon(true);
            return t;
        });
        exec.scheduleAtFixedRate(this::sampleSafely, 5, 5, TimeUnit.SECONDS);
    }

    @PreDestroy
    void stop() { if (exec != null) exec.shutdownNow(); }

    public void track(Collection<String> symbols) { tracked.addAll(symbols); }

    void sampleSafely() {
        try {
            LocalDate today = LocalDate.now(IST);
            if (!today.equals(day)) {
                minutes.clear(); lastFolded.clear(); book.clear(); tracked.clear(); latestTotals.clear();
                day = today;
            }
            for (String s : tracked) { foldFlow(s); sampleBook(s); }
        } catch (Exception e) {
            log.warn("[RALLY-FLOW] Sampling error (non-fatal): {}", e.getMessage());
        }
    }

    private void foldFlow(String symbol) {
        List<MarketDataService.OrderFlowSnapshot> hist = marketData.getOrderFlowHistory(symbol);
        if (hist == null || hist.isEmpty()) return;
        Instant cutoff = Instant.now().minusMillis(FINALISED_AFTER_MS);
        Instant last = lastFolded.get(symbol);
        Instant newest = last;
        NavigableMap<LocalDateTime, Minute> map = minutes.computeIfAbsent(symbol, k -> new TreeMap<>());
        synchronized (map) {
            for (var s : hist) {
                Instant at = s.capturedAt();
                if (at == null || at.isAfter(cutoff)) continue;
                if (last != null && !at.isAfter(last)) continue;
                LocalDateTime minute = LocalDateTime.ofInstant(at, IST).truncatedTo(ChronoUnit.MINUTES);
                if (!minute.toLocalDate().equals(day)) continue;
                Minute m = map.computeIfAbsent(minute, k -> new Minute());
                m.buy += s.buyVolume();
                m.sell += s.sellVolume();
                if (s.price() > 0) { m.high = Math.max(m.high, s.price()); m.low = Math.min(m.low, s.price()); m.close = s.price(); }
                if (newest == null || at.isAfter(newest)) newest = at;
            }
            while (map.size() > MAX_MINUTES) map.pollFirstEntry();
        }
        if (newest != null) lastFolded.put(symbol, newest);
    }

    /**
     * Keeps the latest whole-book totals for tracked symbols. Read-only listener on
     * the shared tick stream: one map write, never throws back into the pipeline.
     */
    @EventListener
    public void onTick(TickReceivedEvent tick) {
        try {
            String symbol = tick.getTradingSymbol();
            if (symbol == null || !tracked.contains(symbol)) return;
            latestTotals.put(symbol, new long[]{tick.getTotalBuyQuantity(), tick.getTotalSellQuantity(),
                    System.currentTimeMillis()});
        } catch (Exception ignored) {
            // never affects the shared tick pipeline
        }
    }

    private void sampleBook(String symbol) {
        long[] t = latestTotals.get(symbol);
        if (t == null || System.currentTimeMillis() - t[2] > TOTALS_STALE_MS) return; // no fresh totals
        long bid = t[0], ask = t[1];
        if (bid <= 0 && ask <= 0) return;
        Deque<BookSample> q = book.computeIfAbsent(symbol, k -> new ArrayDeque<>());
        synchronized (q) {
            q.addLast(new BookSample(Instant.now(), bid, ask));
            Instant cut = Instant.now().minusMillis(BOOK_WINDOW_MS);
            while (!q.isEmpty() && q.peekFirst().at().isBefore(cut)) q.pollFirst();
        }
    }

    /** Completed minutes (current forming minute excluded), oldest first, as copies. */
    public List<Minute> completedMinutes(String symbol) {
        NavigableMap<LocalDateTime, Minute> map = minutes.get(symbol);
        if (map == null) return List.of();
        LocalDateTime current = LocalDateTime.now(IST).truncatedTo(ChronoUnit.MINUTES);
        List<Minute> out = new ArrayList<>();
        synchronized (map) {
            for (Minute m : map.headMap(current, false).values()) out.add(m.copy());
        }
        return out;
    }

    /** Book samples of the last 5 minutes, oldest first. */
    public List<BookSample> bookSamples(String symbol) {
        Deque<BookSample> q = book.get(symbol);
        if (q == null) return List.of();
        synchronized (q) { return new ArrayList<>(q); }
    }

    /**
     * ABSORPTION at {@code level} then a DELTA FLIP (LONG; SHORT mirrored):
     *  - absorption: >= absorbMinMinutes of the last absorbWindowMinutes traded AT the
     *    level (low within nearLevel of it) with delta against the trade on volume
     *    >= absorbVolumeMultiple x the average minute;
     *  - flip: AFTER the latest absorption minute, one of the last flipLookbackMinutes
     *    has delta >= flipDeltaPct of its volume in the trade's favour and closed
     *    on the trade side of the level.
     */
    public FlowCheck checkAbsorptionFlip(String symbol, boolean isLong, double level, double nearLevel) {
        List<Minute> done = completedMinutes(symbol);
        if (done.size() < config.getFlowMinMinutes()) {
            String why = String.format("Collecting order flow (%d of %d minutes)", done.size(), config.getFlowMinMinutes());
            return new FlowCheck(false, why, false, why);
        }
        // "Heavy" is judged against the last 30 minutes, not the whole day: the opening
        // half-hour's volume would otherwise make midday absorption almost impossible to see.
        double avgVol = done.subList(Math.max(0, done.size() - 30), done.size()).stream()
                .mapToLong(Minute::volume).average().orElse(0);
        if (avgVol <= 0) return new FlowCheck(false, "No traded volume recorded", false, "No traded volume recorded");
        int n = done.size();
        int count = 0, lastIdx = -1;
        long absorbedDelta = 0;
        for (int i = Math.max(0, n - config.getAbsorbWindowMinutes()); i < n; i++) {
            Minute m = done.get(i);
            boolean against = isLong ? m.delta() < 0 : m.delta() > 0;
            boolean atLevel = isLong ? m.low <= level + nearLevel : m.high >= level - nearLevel;
            if (against && atLevel && m.volume() >= avgVol * config.getAbsorbVolumeMultiple()) {
                count++; lastIdx = i; absorbedDelta += m.delta();
            }
        }
        boolean absorption = count >= config.getAbsorbMinMinutes();
        String aNote = absorption
                ? String.format("%d heavy %s minutes absorbed at %.2f (delta %+d)", count, isLong ? "selling" : "buying", level, absorbedDelta)
                : String.format("%d of %d heavy %s minutes at %.2f", count, config.getAbsorbMinMinutes(), isLong ? "selling" : "buying", level);
        if (!absorption) return new FlowCheck(false, aNote, false, "Waiting for absorption first");
        double best = 0;
        for (int i = Math.max(Math.max(0, n - config.getFlipLookbackMinutes()), lastIdx + 1); i < n; i++) {
            Minute m = done.get(i);
            if (m.volume() <= 0) continue;
            double pct = (isLong ? m.delta() : -m.delta()) / (double) m.volume();
            best = Math.max(best, pct);
            boolean closedRight = isLong ? m.close > level : m.close < level;
            if (pct >= config.getFlipDeltaPct() && closedRight) {
                return new FlowCheck(true, aNote, true, String.format("%s took control (%.0f%% delta), closed %s %.2f",
                        isLong ? "Buyers" : "Sellers", pct * 100, isLong ? "above" : "below", level));
            }
        }
        return new FlowCheck(true, aNote, false, String.format("No flip yet - best %.0f%% (need %.0f%% and a close %s the level)",
                best * 100, config.getFlipDeltaPct() * 100, isLong ? "above" : "below"));
    }
}