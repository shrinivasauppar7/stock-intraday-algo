package com.trading.rallyday.data;

import com.trading.marketdata.service.InstrumentCacheService;
import com.trading.rallyday.domain.RallyModels.Bar;
import com.trading.rallyday.domain.RallyModels.Baseline;
import com.trading.rallyday.domain.RallyModels.QuoteSnap;
import com.trading.shared.marketdata.Nifty500ConstituentService;
import com.zerodhatech.kiteconnect.KiteConnect;
import com.zerodhatech.kiteconnect.kitehttp.exceptions.KiteException;
import com.zerodhatech.models.HistoricalData;
import com.zerodhatech.models.Quote;
import jakarta.annotation.PostConstruct;
import jakarta.annotation.PreDestroy;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;

import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.LocalTime;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Date;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;

/**
 * RallyMarketData - all market data the Rally of the Day strategy uses, on
 * its OWN threads (nothing here can slow down another strategy):
 *
 *  1. QUOTES (every 30s): Kite getQuote for the whole Nifty 500 universe in
 *     batches of 250 (plus NIFTY 50). One quote carries price, open/high/low,
 *     previous close, day volume, exchange VWAP, total buy/sell quantity and
 *     circuit limits - restart-safe, no candle history needed for those.
 *  2. BASELINES (once a day, throttled ~2 calls/s): daily candles per symbol
 *     -> 20-day average volume and turnover, 20-day and 52-week high/low,
 *     previous day's high/low/close, daily ATR.
 *  3. 5-MIN BARS for the tracked set only (shortlist + open trades): the last
 *     ~6 days once, then today's bars refreshed every 5 minutes. Multi-day
 *     history lets EMA50 work from the open.
 *
 * Read-only use of KiteConnect / InstrumentCacheService / Nifty500 list.
 */
@Service
public class RallyMarketData {

    private static final Logger log = LoggerFactory.getLogger(RallyMarketData.class);
    private static final ZoneId IST = ZoneId.of("Asia/Kolkata");
    private static final String NIFTY_KEY = "NSE:NIFTY 50";
    private static final int QUOTE_BATCH = 250;
    private static final long HIST_THROTTLE_MS = 500;      // ~2 historical calls per second

    private final KiteConnect kite;
    private final InstrumentCacheService instruments;
    private final Nifty500ConstituentService nifty500;
    private final com.trading.rallyday.config.RallyDayConfig config;

    private final Map<String, QuoteSnap> quotes = new ConcurrentHashMap<>();
    private volatile QuoteSnap niftyQuote;
    private final Map<String, Baseline> baselines = new ConcurrentHashMap<>();
    private final Map<String, Long> baselineFailAt = new ConcurrentHashMap<>();
    private final Map<String, List<Bar>> priorBars = new ConcurrentHashMap<>();   // before today
    private final Map<String, List<Bar>> todayBars = new ConcurrentHashMap<>();
    private final Map<String, Long> barsRefreshedAt = new ConcurrentHashMap<>();
    private final Set<String> tracked = ConcurrentHashMap.newKeySet();
    private volatile LocalDate day = LocalDate.now(IST);
    private volatile Instant lastQuoteAt;

    private ScheduledExecutorService quoteExec;
    private ScheduledExecutorService histExec;

    public RallyMarketData(KiteConnect kite, InstrumentCacheService instruments, Nifty500ConstituentService nifty500,
                           com.trading.rallyday.config.RallyDayConfig config) {
        this.kite = kite;
        this.instruments = instruments;
        this.nifty500 = nifty500;
        this.config = config;
    }

    @PostConstruct
    void start() {
        quoteExec = Executors.newSingleThreadScheduledExecutor(daemon("rally-quotes"));
        histExec = Executors.newSingleThreadScheduledExecutor(daemon("rally-history"));
        quoteExec.scheduleWithFixedDelay(() -> safe("quotes", this::refreshQuotes), 10, 30, TimeUnit.SECONDS);
        histExec.scheduleWithFixedDelay(() -> safe("history", this::historyCycle), 15, 20, TimeUnit.SECONDS);
    }

    @PreDestroy
    void stop() {
        if (quoteExec != null) quoteExec.shutdownNow();
        if (histExec != null) histExec.shutdownNow();
    }

    private static java.util.concurrent.ThreadFactory daemon(String name) {
        return r -> { Thread t = new Thread(r, name); t.setDaemon(true); return t; };
    }

    private void safe(String what, Runnable r) {
        try {
            resetIfNewDay();
            if (!config.isEnabled()) return;   // disabled: no API calls at all
            r.run();
        } catch (Exception e) {
            log.warn("[RALLY-DATA] {} cycle failed (retries next cycle): {}", what, e.getMessage());
        }
    }

    private void resetIfNewDay() {
        LocalDate today = LocalDate.now(IST);
        if (!today.equals(day)) {
            quotes.clear();
            niftyQuote = null;
            baselines.clear();
            baselineFailAt.clear();
            priorBars.clear();
            todayBars.clear();
            barsRefreshedAt.clear();
            tracked.clear();
            day = today;
        }
    }

    private static boolean sessionWindow() {
        LocalTime t = LocalTime.now(IST);
        return !t.isBefore(LocalTime.of(9, 14)) && !t.isAfter(LocalTime.of(15, 31));
    }

    // ── Universe ─────────────────────────────────────────────────────

    public List<String> universe() {
        return new ArrayList<>(nifty500.getConstituents());
    }

    // ── 1. Quotes ────────────────────────────────────────────────────

    private void refreshQuotes() {
        if (!sessionWindow()) return;
        List<String> syms = universe();
        if (syms.isEmpty()) return;
        List<String> keys = new ArrayList<>();
        for (String s : syms) keys.add("NSE:" + s);
        keys.add(NIFTY_KEY);
        Instant now = Instant.now();
        for (int i = 0; i < keys.size(); i += QUOTE_BATCH) {
            String[] batch = keys.subList(i, Math.min(keys.size(), i + QUOTE_BATCH)).toArray(new String[0]);
            try {
                Map<String, Quote> res = kite.getQuote(batch);
                if (res == null) continue;
                for (Map.Entry<String, Quote> e : res.entrySet()) {
                    Quote q = e.getValue();
                    if (q == null || q.ohlc == null || q.lastPrice <= 0) continue;
                    String sym = e.getKey().startsWith("NSE:") ? e.getKey().substring(4) : e.getKey();
                    QuoteSnap snap = new QuoteSnap(sym, q.lastPrice, q.ohlc.open, q.ohlc.high, q.ohlc.low, q.ohlc.close,
                            q.volumeTradedToday, q.averagePrice, q.buyQuantity, q.sellQuantity,
                            q.upperCircuitLimit, q.lowerCircuitLimit, now);
                    if (NIFTY_KEY.equals(e.getKey())) niftyQuote = snap; else quotes.put(sym, snap);
                }
            } catch (KiteException | Exception ex) {
                log.warn("[RALLY-DATA] Quote batch {} failed: {}", i / QUOTE_BATCH, ex.getMessage());
            }
            sleep(1100); // Kite quote API: about 1 request per second
        }
        lastQuoteAt = now;
    }

    public QuoteSnap quote(String symbol) { return quotes.get(symbol); }
    public QuoteSnap niftyQuote() { return niftyQuote; }
    public Instant lastQuoteAt() { return lastQuoteAt; }
    public int quoteCount() { return quotes.size(); }

    /** Fresh single-symbol quote (used for trade management and fresh-price checks). */
    public QuoteSnap liveQuote(String symbol) throws KiteException, java.io.IOException, org.json.JSONException {
        Map<String, Quote> res = kite.getQuote(new String[]{"NSE:" + symbol});
        Quote q = res == null ? null : res.get("NSE:" + symbol);
        if (q == null || q.ohlc == null || q.lastPrice <= 0) return null;
        QuoteSnap snap = new QuoteSnap(symbol, q.lastPrice, q.ohlc.open, q.ohlc.high, q.ohlc.low, q.ohlc.close,
                q.volumeTradedToday, q.averagePrice, q.buyQuantity, q.sellQuantity,
                q.upperCircuitLimit, q.lowerCircuitLimit, Instant.now());
        quotes.put(symbol, snap);
        return snap;
    }

    // ── 2 + 3. History cycle (baselines, then bars for tracked symbols) ──

    public void track(Collection<String> symbols) { tracked.addAll(symbols); }

    private void historyCycle() {
        LocalTime t = LocalTime.now(IST);
        if (t.isBefore(LocalTime.of(8, 0)) || t.isAfter(LocalTime.of(15, 35))) return;
        // Tracked symbols' bars first (they matter for live decisions), then baselines.
        for (String s : new ArrayList<>(tracked)) {
            Long at = barsRefreshedAt.get(s);
            if (at == null || System.currentTimeMillis() - at > 4.5 * 60_000) loadBars(s);
        }
        int loaded = 0;
        for (String s : universe()) {
            if (baselines.containsKey(s)) continue;
            Long failed = baselineFailAt.get(s);
            if (failed != null && System.currentTimeMillis() - failed < 10 * 60_000) continue;
            loadBaseline(s);
            if (++loaded >= 30) break; // ~15s per cycle; the next cycle continues
        }
    }

    private Long token(String symbol) {
        try { return instruments.getToken("NSE", symbol); } catch (Exception e) { return null; }
    }

    private List<HistoricalData> history(String symbol, LocalDateTime from, LocalDateTime to, String interval) {
        Long tok = token(symbol);
        if (tok == null) return List.of();
        try {
            // The Kite SDK formats these Dates as "yyyy-MM-dd HH:mm:ss" in the JVM's DEFAULT timezone
            // (UTC on Railway) and Kite reads that text as IST. Building the Date in the default zone
            // makes the formatted text equal to the intended IST wall-clock time on any server clock
            // (before this, on a UTC server "until 15:10" was sent as "until 09:40").
            HistoricalData h = kite.getHistoricalData(kiteDate(from), kiteDate(to), String.valueOf(tok),
                    interval, false, false);
            return h == null || h.dataArrayList == null ? List.of() : h.dataArrayList;
        } catch (KiteException | Exception e) {
            log.debug("[RALLY-DATA] History {} {} failed: {}", symbol, interval, e.getMessage());
            return List.of();
        } finally {
            sleep(HIST_THROTTLE_MS);
        }
    }

    /** IST wall-clock time -> Date that the Kite SDK formats back to the same wall-clock text. */
    static Date kiteDate(LocalDateTime istWallClock) {
        return Date.from(istWallClock.atZone(ZoneId.systemDefault()).toInstant());
    }

    private static LocalDateTime parseTs(String ts) {
        if (ts == null || ts.length() < 16) return null;
        try { return LocalDateTime.parse(ts.substring(0, 16)); } catch (Exception e) { return null; }
    }

    private void loadBaseline(String symbol) {
        LocalDate today = LocalDate.now(IST);
        List<HistoricalData> d = history(symbol, today.minusDays(400).atStartOfDay(), LocalDateTime.now(IST), "day");
        List<HistoricalData> done = new ArrayList<>();
        for (HistoricalData h : d) {
            LocalDateTime ts = parseTs(h.timeStamp);
            if (ts != null && ts.toLocalDate().isBefore(today)) done.add(h);   // completed days only
        }
        if (done.size() < 21) { baselineFailAt.put(symbol, System.currentTimeMillis()); return; }
        int n = done.size();
        double vol = 0, turn = 0, hi20 = Double.NEGATIVE_INFINITY, lo20 = Double.POSITIVE_INFINITY;
        for (int i = n - 20; i < n; i++) {
            HistoricalData h = done.get(i);
            vol += h.volume;
            turn += h.volume * h.close;
            hi20 = Math.max(hi20, h.high);
            lo20 = Math.min(lo20, h.low);
        }
        double hi52 = Double.NEGATIVE_INFINITY, lo52 = Double.POSITIVE_INFINITY;
        for (int i = Math.max(0, n - 250); i < n; i++) { hi52 = Math.max(hi52, done.get(i).high); lo52 = Math.min(lo52, done.get(i).low); }
        double trSum = 0;
        for (int i = n - 14; i < n; i++) {
            HistoricalData c = done.get(i), p = done.get(i - 1);
            trSum += Math.max(c.high - c.low, Math.max(Math.abs(c.high - p.close), Math.abs(c.low - p.close)));
        }
        HistoricalData prev = done.get(n - 1);
        baselines.put(symbol, new Baseline(vol / 20, turn / 20, hi20, lo20, hi52, lo52,
                prev.high, prev.low, prev.close, trSum / 14));
    }

    public Baseline baseline(String symbol) { return baselines.get(symbol); }
    public int baselineCount() { return baselines.size(); }

    private void loadBars(String symbol) {
        LocalDate today = LocalDate.now(IST);
        LocalDateTime now = LocalDateTime.now(IST);
        if (!priorBars.containsKey(symbol)) {
            List<Bar> prior = new ArrayList<>();
            for (HistoricalData h : history(symbol, today.minusDays(9).atTime(9, 15), today.atStartOfDay(), "5minute")) {
                LocalDateTime ts = parseTs(h.timeStamp);
                if (ts != null && ts.toLocalDate().isBefore(today)) prior.add(new Bar(ts, h.open, h.high, h.low, h.close, h.volume));
            }
            if (!prior.isEmpty()) priorBars.put(symbol, prior);
        }
        if (now.toLocalTime().isBefore(LocalTime.of(9, 20))) return;
        List<Bar> bars = new ArrayList<>();
        for (HistoricalData h : history(symbol, today.atTime(9, 15), now, "5minute")) {
            LocalDateTime ts = parseTs(h.timeStamp);
            // completed bars only: a bar is done once its 5 minutes have passed
            if (ts != null && ts.toLocalDate().equals(today) && !ts.plusMinutes(5).isAfter(now)) {
                bars.add(new Bar(ts, h.open, h.high, h.low, h.close, h.volume));
            }
        }
        if (!bars.isEmpty()) {
            todayBars.put(symbol, bars);
            barsRefreshedAt.put(symbol, System.currentTimeMillis());
        }
    }

    /** Today's completed 5-min bars (empty if not loaded yet). */
    public List<Bar> today(String symbol) { return todayBars.getOrDefault(symbol, List.of()); }

    /** Prior days + today, oldest first (for EMA/ATR). */
    public List<Bar> series(String symbol) {
        List<Bar> out = new ArrayList<>(priorBars.getOrDefault(symbol, List.of()));
        out.addAll(today(symbol));
        return out;
    }

    private static void sleep(long ms) {
        try { Thread.sleep(ms); } catch (InterruptedException e) { Thread.currentThread().interrupt(); }
    }
}