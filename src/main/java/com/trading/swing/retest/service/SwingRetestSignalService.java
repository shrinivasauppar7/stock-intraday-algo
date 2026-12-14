package com.trading.swing.retest.service;

import com.trading.domain.Candle;
import com.trading.events.CandleCompleteEvent;
import com.trading.momentumstockofday.domain.MomentumCandidate;
import com.trading.momentumstockofday.service.MomentumCandleService;
import com.trading.swing.retest.config.SwingRetestConfig;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.context.event.EventListener;
import org.springframework.stereotype.Service;

import java.time.DayOfWeek;
import java.time.LocalDate;
import java.time.ZoneId;
import java.time.temporal.TemporalAdjusters;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.Deque;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentLinkedDeque;

/**
 * SwingRetestSignalService — finds DAILY levels and detects intraday
 * RETESTS of them on 5-minute candles (multiple retests per level).
 *
 * LEVELS (computed once per symbol per day, from completed daily candles):
 * MAJOR LEVELS ONLY, from about ONE YEAR of daily candles (per explicit user request):
 *   DAILY_SR         - a zone where >= minLevelTouches (3) daily swing
 *                      pivots (each beating pivotStrength = 3 days on both
 *                      sides) cluster within levelMergeDailyAtr x daily
 *                      ATR, over the last levelLookbackDays (250 ~ 1 year) days
 *   YEAR_HIGH / YEAR_LOW - the highest high / lowest low of that same window
 *                      (52-week high / low), when includeYearHighLow is on
 *   PDH / PDL and PWH / PWL (previous day / week high and low) are OFF by
 *   default (usePrevDayLevels / usePrevWeekLevels) - they are not major levels.
 *   The previous day's CLOSE is deliberately NOT used - it is a minor
 *   level, and as a target it cut trades short or failed the room check.
 *   Levels closer than levelMergeDailyAtr x daily ATR are merged.
 *
 * RETEST RULES (LONG; SHORT is the exact mirror) - replayed over today's
 * completed 5-min candles every evaluation, so the result is deterministic
 * and survives restarts:
 *   1. ARM     - a candle CLOSES above the level by armAtr x ATR(5m):
 *                old resistance has flipped to support.
 *   2. AWAY    - price must leave the level (a candle low above the
 *                touch zone) before a touch counts as a new retest.
 *   3. RETEST  - a candle's low reaches the level +/- retestToleranceAtr.
 *                Each such touch counts, up to maxRetestsPerLevel.
 *   4. KILL    - a candle CLOSES below the level by killAtr x ATR: the
 *                level is dead for the rest of the day.
 *   5. TRIGGER - the LATEST completed candle is a counted retest that
 *                closes back above the level, in its upper half, on
 *                volume <= maxRetestVolumeMultiple x recent average.
 *
 * Owns its own full-day 5-min candle buffer (listens to the shared
 * CandleCompleteEvent stream) - no dependency on Momentum's or Dual
 * Entry's buffers. Reads daily candles through MomentumCandleService's
 * read-only, cached getDailyCandlesPublic() accessor (no extra API calls
 * when Momentum already fetched them today, no shared state written).
 */
@Service
@RequiredArgsConstructor
@Slf4j
public class SwingRetestSignalService {

    private static final ZoneId IST = ZoneId.of("Asia/Kolkata");
    private static final int MAX_CANDLES_PER_DAY = 80;

    private final SwingRetestConfig config;
    private final MomentumCandleService dailyData; // read-only: getDailyCandlesPublic only
    // FIX 2 (restart backfill): used ONLY to load today's 5-min candles once per
    // symbol when the live buffer is missing part of the day (app restarted mid-session).
    private final com.zerodhatech.kiteconnect.KiteConnect kiteConnect;
    private final com.trading.marketdata.service.InstrumentCacheService instrumentCache;

    private final Map<String, Deque<MomentumCandidate.Candle>> dayCandles = new ConcurrentHashMap<>();
    private final Map<String, List<Level>> levelCache = new ConcurrentHashMap<>();
    private final Set<String> attemptedRetests = ConcurrentHashMap.newKeySet();
    // Back-off for symbols whose daily candles could not be loaded yet, so a
    // failing fetch isn't retried on every tick / dashboard refresh.
    private final Map<String, Long> levelFailAt = new ConcurrentHashMap<>();
    private static final long LEVEL_RETRY_MS = 5 * 60_000;

    // FIX 2 (restart backfill) state
    private final Object bufferLock = new Object();             // guards buffer replace vs live append
    private final Set<String> backfillDone = ConcurrentHashMap.newKeySet();
    private final Map<String, Long> backfillFailAt = new ConcurrentHashMap<>();
    private static final long BACKFILL_RETRY_MS = 2 * 60_000;
    private static final java.time.LocalTime SESSION_OPEN = java.time.LocalTime.of(9, 15);
    private volatile LocalDate bufferDate = null;

    public record Level(String name, double price) {}

    public record RetestSignal(boolean triggered, boolean liveLevel, String direction,
                               String levelName, double levelPrice, int retestNo,
                               double nextLevelPrice,  // NaN when none exists beyond entry
                               double atr5m, double vwap,
                               MomentumCandidate.Candle trigger, String key, String note) {
        static RetestSignal none(String direction, String note) {
            return new RetestSignal(false, false, direction, null, 0, 0, Double.NaN, 0, 0, null, null, note);
        }
    }

    // ── Own candle buffer ────────────────────────────────────────────

    @EventListener
    public void onCandleComplete(CandleCompleteEvent event) {
        try {
            Candle c = event.getCandle();
            if (c == null || !"5minute".equals(c.getTimeframe())) return;
            String symbol = c.getTradingSymbol();
            if (symbol == null || c.getOpen() == null || c.getHigh() == null || c.getLow() == null
                    || c.getClose() == null || c.getCandleTime() == null) return;
            resetIfNewDay();
            var candle = new MomentumCandidate.Candle(c.getOpen().doubleValue(), c.getHigh().doubleValue(),
                    c.getLow().doubleValue(), c.getClose().doubleValue(),
                    c.getCandleTime().toString(), c.getVolume());
            synchronized (bufferLock) {
                Deque<MomentumCandidate.Candle> buf = dayCandles.computeIfAbsent(symbol, k -> new ConcurrentLinkedDeque<>());
                // A backfilled buffer may already hold this exact candle (same IST minute) - replace, don't duplicate.
                var lastC = buf.peekLast();
                var key = istMinute(candle.timestamp());
                if (lastC != null && key != null && key.equals(istMinute(lastC.timestamp()))) buf.pollLast();
                buf.addLast(candle);
                while (buf.size() > MAX_CANDLES_PER_DAY) buf.pollFirst();
            }
        } catch (Exception e) {
            log.warn("[SWING-RETEST] Error buffering candle (non-fatal, shared pipeline unaffected): {}", e.getMessage());
        }
    }

    private void resetIfNewDay() {
        LocalDate today = LocalDate.now(IST);
        if (!today.equals(bufferDate)) {
            dayCandles.clear();
            levelCache.clear();
            levelFailAt.clear();
            attemptedRetests.clear();
            backfillDone.clear();
            backfillFailAt.clear();
            bufferDate = today;
        }
    }

    public List<MomentumCandidate.Candle> todayCandles(String symbol) {
        resetIfNewDay();
        ensureBackfilled(symbol);
        Deque<MomentumCandidate.Candle> buf = dayCandles.get(symbol);
        return buf == null ? List.of() : new ArrayList<>(buf);
    }

    // ── FIX 2: restart backfill ──────────────────────────────────────
    //
    // After a mid-day restart the live buffer only holds candles since the
    // restart, so retest counts would start again from zero and VWAP would be
    // wrong. Once per symbol per day, if the buffer holds fewer completed
    // candles than the session so far should have, today's 5-min candles are
    // loaded from Kite's historical API and merged with the live ones (keyed
    // by IST minute, live candle wins on a clash). When the app was running
    // from the open, the buffer is already complete and NO API call is made,
    // so the normal pipeline is completely unchanged.

    private void ensureBackfilled(String symbol) {
        if (backfillDone.contains(symbol)) return;
        java.time.LocalTime now = java.time.LocalTime.now(IST);
        if (now.isBefore(SESSION_OPEN.plusMinutes(5))) return; // nothing completed yet
        long minutes = java.time.Duration.between(SESSION_OPEN,
                now.isAfter(java.time.LocalTime.of(15, 30)) ? java.time.LocalTime.of(15, 30) : now).toMinutes();
        int expected = (int) (minutes / 5);
        Deque<MomentumCandidate.Candle> existing = dayCandles.get(symbol);
        if (existing != null && existing.size() >= expected - 1) { // complete (allow the in-flight candle)
            backfillDone.add(symbol);
            return;
        }
        Long failedAt = backfillFailAt.get(symbol);
        if (failedAt != null && System.currentTimeMillis() - failedAt < BACKFILL_RETRY_MS) return;

        try {
            Long token = instrumentCache.getToken("NSE", symbol);
            if (token == null) { backfillFailAt.put(symbol, System.currentTimeMillis()); return; }
            java.time.LocalDateTime from = LocalDate.now(IST).atTime(SESSION_OPEN);
            java.time.LocalDateTime to = java.time.LocalDateTime.now(IST);
            var data = kiteConnect.getHistoricalData(kiteDate(from), kiteDate(to),
                    String.valueOf(token), "5minute", false, false);
            if (data == null || data.dataArrayList == null || data.dataArrayList.isEmpty()) {
                backfillFailAt.put(symbol, System.currentTimeMillis());
                return;
            }
            java.util.TreeMap<java.time.LocalDateTime, MomentumCandidate.Candle> merged = new java.util.TreeMap<>();
            for (Object o : data.dataArrayList) {
                var d = (com.zerodhatech.models.HistoricalData) o;
                var key = istMinute(d.timeStamp);
                if (key == null || !key.toLocalDate().equals(LocalDate.now(IST))) continue;
                if (key.plusMinutes(5).isAfter(to)) continue; // still forming - not a completed candle
                merged.put(key, new MomentumCandidate.Candle(d.open, d.high, d.low, d.close, d.timeStamp, d.volume));
            }
            synchronized (bufferLock) {
                Deque<MomentumCandidate.Candle> live = dayCandles.get(symbol);
                if (live != null) {
                    for (var c : live) {
                        var key = istMinute(c.timestamp());
                        if (key == null) { // unparseable live timestamp - don't risk a broken merge
                            backfillDone.add(symbol);
                            return;
                        }
                        merged.put(key, c);
                    }
                }
                Deque<MomentumCandidate.Candle> rebuilt = new ConcurrentLinkedDeque<>(merged.values());
                while (rebuilt.size() > MAX_CANDLES_PER_DAY) rebuilt.pollFirst();
                dayCandles.put(symbol, rebuilt);
            }
            backfillDone.add(symbol);
            log.info("[SWING-RETEST] Backfilled {} with {} candles for today (restart recovery)", symbol, merged.size());
        } catch (com.zerodhatech.kiteconnect.kitehttp.exceptions.KiteException | Exception e) {
            backfillFailAt.put(symbol, System.currentTimeMillis());
            log.warn("[SWING-RETEST] Candle backfill failed for {} (retry in 2 min): {}", symbol, e.getMessage());
        }
    }

    /**
     * IST wall-clock time -> Date for the Kite SDK. The SDK formats Dates as
     * "yyyy-MM-dd HH:mm:ss" in the JVM's default zone and Kite reads that text
     * as IST, so the Date must carry the IST wall-clock time in the JVM zone.
     * The old code built the Date in IST, so on Railway (JVM in UTC) Kite was
     * asked for 03:45..(now - 5h30) and returned nothing - the restart reload
     * never worked. Same conversion as Rally's kiteDate().
     */
    static java.util.Date kiteDate(java.time.LocalDateTime istWallClock) {
        return java.util.Date.from(istWallClock.atZone(ZoneId.systemDefault()).toInstant());
    }

    /** Parses a candle timestamp in any of the formats seen (local, offset, +0530, Z) to an IST minute. */
    private static java.time.LocalDateTime istMinute(String ts) {
        if (ts == null || ts.length() < 16) return null;
        try {
            String t = ts.trim().replace(' ', 'T');
            if (t.endsWith("Z")) {
                return java.time.Instant.parse(t).atZone(IST).toLocalDateTime().withSecond(0).withNano(0);
            }
            var m = java.util.regex.Pattern.compile("([+-]\\d{2}):?(\\d{2})$").matcher(t);
            if (m.find() && t.length() > 19) {
                String iso = t.substring(0, m.start()) + m.group(1) + ":" + m.group(2);
                return java.time.OffsetDateTime.parse(iso).atZoneSameInstant(IST).toLocalDateTime().withSecond(0).withNano(0);
            }
            return java.time.LocalDateTime.parse(t.substring(0, 16)).withSecond(0).withNano(0);
        } catch (Exception e) {
            return null;
        }
    }

    public double atr(List<MomentumCandidate.Candle> candles, int period) {
        if (candles.size() < 2) return 0;
        double sum = 0;
        int n = 0;
        for (int i = Math.max(1, candles.size() - period); i < candles.size(); i++) {
            var c = candles.get(i);
            double pc = candles.get(i - 1).close();
            sum += Math.max(c.high() - c.low(), Math.max(Math.abs(c.high() - pc), Math.abs(c.low() - pc)));
            n++;
        }
        return n > 0 ? sum / n : 0;
    }

    /** Current 5-min ATR(14) for trade management (trailing stop). */
    public double currentAtr5m(String symbol) {
        return atr(todayCandles(symbol), 14);
    }

    private double vwap(List<MomentumCandidate.Candle> candles) {
        double pv = 0, v = 0;
        for (var c : candles) {
            pv += (c.high() + c.low() + c.close()) / 3.0 * c.volume();
            v += c.volume();
        }
        return v > 0 ? pv / v : candles.get(candles.size() - 1).close();
    }

    public void markAttempted(String key) {
        if (key != null) attemptedRetests.add(key);
    }

    // ── Daily levels ─────────────────────────────────────────────────

    public List<Level> levels(String symbol) {
        resetIfNewDay();
        List<Level> cached = levelCache.get(symbol);
        if (cached != null) return cached;
        Long failedAt = levelFailAt.get(symbol);
        if (failedAt != null && System.currentTimeMillis() - failedAt < LEVEL_RETRY_MS) return List.of();

        String todayIso = LocalDate.now(IST).toString();
        List<MomentumCandidate.Candle> daily = dailyData.getDailyCandlesPublic(symbol).stream()
                .filter(c -> c.timestamp() != null && !c.timestamp().startsWith(todayIso)) // completed days only
                .toList();
        if (daily.size() < 30) { // not enough history yet - retry in 5 minutes
            levelFailAt.put(symbol, System.currentTimeMillis());
            return List.of();
        }

        double dAtr = atr(daily, 14);
        double tol = dAtr * config.getLevelMergeDailyAtr();
        List<Level> raw = new ArrayList<>();

        if (config.isUsePrevDayLevels()) {                    // off by default - not a major level
            var prev = daily.get(daily.size() - 1);
            raw.add(new Level("PDH", prev.high()));
            raw.add(new Level("PDL", prev.low()));
        }

        if (config.isUsePrevWeekLevels()) {                   // off by default - not a major level
            // Previous calendar week (Mon-Fri before this week's Monday).
            LocalDate thisMonday = LocalDate.now(IST).with(TemporalAdjusters.previousOrSame(DayOfWeek.MONDAY));
            String prevMon = thisMonday.minusWeeks(1).toString(), thisMon = thisMonday.toString();
            var prevWeek = daily.stream().filter(c -> {
                String d = c.timestamp().substring(0, 10);
                return d.compareTo(prevMon) >= 0 && d.compareTo(thisMon) < 0;
            }).toList();
            if (!prevWeek.isEmpty()) {
                raw.add(new Level("PWH", prevWeek.stream().mapToDouble(MomentumCandidate.Candle::high).max().orElse(0)));
                raw.add(new Level("PWL", prevWeek.stream().mapToDouble(MomentumCandidate.Candle::low).min().orElse(0)));
            }
        }

        // Major daily S/R: cluster swing pivots from the ~1-year lookback window.
        var window = daily.subList(Math.max(0, daily.size() - config.getLevelLookbackDays()), daily.size());
        if (config.isIncludeYearHighLow()) {
            // 52-week high / low over the same window.
            raw.add(new Level("YEAR_HIGH", window.stream().mapToDouble(MomentumCandidate.Candle::high).max().orElse(0)));
            raw.add(new Level("YEAR_LOW", window.stream().mapToDouble(MomentumCandidate.Candle::low).min().orElse(0)));
        }
        int k = config.getPivotStrength();
        List<Double> pivots = new ArrayList<>();
        for (int i = k; i < window.size() - k; i++) {
            boolean ph = true, pl = true;
            for (int j = 1; j <= k; j++) {
                ph &= window.get(i).high() > window.get(i - j).high() && window.get(i).high() > window.get(i + j).high();
                pl &= window.get(i).low() < window.get(i - j).low() && window.get(i).low() < window.get(i + j).low();
            }
            if (ph) pivots.add(window.get(i).high());
            if (pl) pivots.add(window.get(i).low());
        }
        pivots.sort(Double::compare);
        for (int i = 0; i < pivots.size(); ) {
            int j = i;
            double sum = 0;
            while (j < pivots.size() && pivots.get(j) - pivots.get(i) <= tol) { sum += pivots.get(j); j++; }
            if (j - i >= config.getMinLevelTouches()) raw.add(new Level("DAILY_SR", sum / (j - i)));
            i = j;
        }

        // Merge levels within tolerance; keep the more important name/price.
        List<String> priority = List.of("YEAR_HIGH", "YEAR_LOW", "DAILY_SR", "PWH", "PWL", "PDH", "PDL");
        raw.sort(Comparator.comparingDouble(Level::price));
        List<Level> merged = new ArrayList<>();
        for (Level l : raw) {
            if (l.price() <= 0) continue;
            Level last = merged.isEmpty() ? null : merged.get(merged.size() - 1);
            if (last != null && l.price() - last.price() <= tol) {
                if (priority.indexOf(l.name()) < priority.indexOf(last.name())) merged.set(merged.size() - 1, l);
            } else {
                merged.add(l);
            }
        }
        levelCache.put(symbol, merged);
        return merged;
    }

    // ── Retest evaluation ────────────────────────────────────────────

    private record Replay(boolean armed, boolean dead, int retests, boolean lastIsRetest) {}

    private Replay replay(List<MomentumCandidate.Candle> candles, double level, boolean isLong, double atr) {
        double arm = atr * config.getArmAtr(), tolZ = atr * config.getRetestToleranceAtr(), kill = atr * config.getKillAtr();
        boolean armed = false, dead = false, away = false, lastIsRetest = false;
        int retests = 0;
        int last = candles.size() - 1;
        for (int i = 0; i <= last; i++) {
            var c = candles.get(i);
            boolean isLast = i == last;
            if (dead) break;
            if (!armed) {
                if (isLong ? c.close() > level + arm : c.close() < level - arm) {
                    armed = true;
                    away = isLong ? c.low() > level + tolZ : c.high() < level - tolZ;
                }
                continue;
            }
            if (isLong ? c.close() < level - kill : c.close() > level + kill) { dead = true; break; }
            boolean touched = isLong ? c.low() <= level + tolZ : c.high() >= level - tolZ;
            if (touched && away) {
                retests++;
                away = false;
                if (isLast) lastIsRetest = true;
            }
            if (isLong ? c.low() > level + tolZ : c.high() < level - tolZ) away = true;
        }
        return new Replay(armed, dead, retests, lastIsRetest);
    }

    public RetestSignal evaluate(MomentumCandidate candidate) {
        String symbol = candidate.getSymbol();
        String direction = candidate.getDirection();
        boolean isLong = "LONG".equals(direction);
        try {
            List<MomentumCandidate.Candle> candles = todayCandles(symbol);
            if (candles.size() < config.getMinIntradayCandles()) {
                return RetestSignal.none(direction, String.format("Collecting candles (%d of %d)",
                        candles.size(), config.getMinIntradayCandles()));
            }
            List<Level> levels = levels(symbol);
            if (levels.isEmpty()) return RetestSignal.none(direction, "Daily levels not available yet");

            double atr5 = atr(candles, 14);
            if (atr5 <= 0) return RetestSignal.none(direction, "No intraday range yet");
            double vw = vwap(candles);
            var trigger = candles.get(candles.size() - 1);

            RetestSignal best = null;
            String watchNote = null;
            double watchDist = Double.MAX_VALUE;
            boolean anyLive = false;

            for (Level lv : levels) {
                Replay r = replay(candles, lv.price(), isLong, atr5);
                // Live = flipped, not killed, and still has a retest left (or is being retested right now).
                boolean live = r.armed() && !r.dead()
                        && (r.retests() < config.getMaxRetestsPerLevel() || r.lastIsRetest());
                if (live) anyLive = true;

                if (r.armed() && !r.dead() && r.lastIsRetest() && r.retests() <= config.getMaxRetestsPerLevel()) {
                    double range = trigger.range();
                    double strength = range > 0
                            ? (isLong ? (trigger.close() - trigger.low()) / range : (trigger.high() - trigger.close()) / range) : 0;
                    boolean closedBack = isLong ? trigger.close() > lv.price() : trigger.close() < lv.price();
                    var prior = candles.subList(Math.max(0, candles.size() - 11), candles.size() - 1);
                    double avgVol = prior.stream().mapToLong(MomentumCandidate.Candle::volume).average().orElse(0);
                    boolean volOk = avgVol <= 0 || trigger.volume() <= avgVol * config.getMaxRetestVolumeMultiple();
                    String key = symbol + "|" + lv.name() + "|" + Math.round(lv.price() * 100) + "|" + r.retests();

                    if (closedBack && strength >= config.getRejectionCloseStrength() && volOk && !attemptedRetests.contains(key)) {
                        double next = nextLevel(levels, trigger.close(), isLong);
                        RetestSignal s = new RetestSignal(true, true, direction, lv.name(), lv.price(), r.retests(),
                                next, atr5, vw, trigger, key, String.format(
                                "Retest #%d of %s %.2f held - rejection close %.2f (strength %.2f)",
                                r.retests(), lv.name(), lv.price(), trigger.close(), strength));
                        if (best == null || Math.abs(lv.price() - trigger.close()) < Math.abs(best.levelPrice() - trigger.close())) best = s;
                        continue;
                    }
                    String why = attemptedRetests.contains(key) ? "already attempted"
                            : !closedBack ? "closed through the level" : !volOk ? "heavy volume into the level"
                            : String.format("weak close (strength %.2f)", strength);
                    double d = Math.abs(lv.price() - trigger.close());
                    if (d < watchDist) { watchDist = d; watchNote = String.format("Retest #%d of %s %.2f - no entry: %s",
                            r.retests(), lv.name(), lv.price(), why); }
                } else if (live) {
                    double d = Math.abs(lv.price() - trigger.close());
                    if (d < watchDist) {
                        watchDist = d;
                        watchNote = String.format("%s %.2f is %s - %d of %d retests used, waiting for price to come back",
                                lv.name(), lv.price(), isLong ? "support" : "resistance", r.retests(), config.getMaxRetestsPerLevel());
                    }
                }
            }
            if (best != null) return best;
            String note = watchNote != null ? watchNote : String.format(
                    "%d daily levels, none flipped to %s yet", levels.size(), isLong ? "support" : "resistance");
            return new RetestSignal(false, anyLive, direction, null, 0, 0, Double.NaN, atr5, vw, trigger, null, note);
        } catch (Exception e) {
            return RetestSignal.none(direction, "Evaluation error: " + e.getMessage());
        }
    }

    /** Nearest daily level beyond {@code price} in the trade direction, or NaN. */
    private double nextLevel(List<Level> levels, double price, boolean isLong) {
        return levels.stream().mapToDouble(Level::price)
                .filter(p -> isLong ? p > price : p < price)
                .reduce((a, b) -> isLong ? Math.min(a, b) : Math.max(a, b))
                .orElse(Double.NaN);
    }
}