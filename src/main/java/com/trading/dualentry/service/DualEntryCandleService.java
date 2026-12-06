package com.trading.dualentry.service;

import com.trading.domain.Candle;
import com.trading.dualentry.config.DualEntryConfig;
import com.trading.events.CandleCompleteEvent;
import com.trading.momentumstockofday.domain.MomentumCandidate;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.context.event.EventListener;
import org.springframework.stereotype.Service;

import java.time.LocalDate;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.Deque;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentLinkedDeque;

/**
 * DualEntryCandleService — ORDER BLOCK signal detection for the Dual
 * Entry strategy (rewritten per explicit user request: "put only order
 * block and volume profile, simple; stock selection same").
 *
 * OWN 5-MIN CANDLE BUFFER (fixes a confirmed real bug in the previous
 * version): the old code read Momentum's buffer, which keeps only the
 * last 20 candles and only for symbols MOMENTUM is tracking - so Dual
 * Entry's trend gate (needed 200 candles) could never pass, and any
 * Dual Entry candidate Momentum wasn't tracking had no candles at all.
 * This class now listens to the same shared CandleCompleteEvent stream
 * itself and keeps the FULL day of 5-min candles for every symbol
 * (~75 per symbol per day, a few MB at most). Zero dependency on, and
 * zero effect on, MomentumCandleService.
 *
 * ORDER BLOCK RULES (LONG; SHORT is the exact mirror):
 *  1. OB candle  = a RED candle (close < open).
 *  2. Impulse    = the next 2 candles are both GREEN, each with range
 *                  >= obImpulseRangeMultiple x average range of the day.
 *  3. Break of structure = the impulse's high exceeds the highest high
 *                  of the obBosLookback candles before the OB candle.
 *  4. Zone       = OB candle's low..high.
 *  5. Intact     = no candle AFTER the impulse (before the current one)
 *                  has traded through the stop level (zone low minus
 *                  obStopAtrBuffer x ATR) - a broken order block is dead.
 *  6. Trigger    = the LATEST completed candle wicks into the zone, does
 *                  not trade through the stop level, closes above the
 *                  zone midpoint, and closes in its own upper half.
 * Each OB zone can trigger at most once per day.
 */
@Service
@RequiredArgsConstructor
@Slf4j
public class DualEntryCandleService {

    private static final ZoneId IST = ZoneId.of("Asia/Kolkata");
    private static final int MAX_CANDLES_PER_DAY = 80; // 9:15-15:30 = 75 five-min candles

    private final DualEntryConfig config;
    // Restart reload only: used to load today's finished 5-min candles ONCE per symbol
    // when the in-memory buffer is missing part of the day (app restarted mid-session).
    private final com.zerodhatech.kiteconnect.KiteConnect kiteConnect;
    private final com.trading.marketdata.service.InstrumentCacheService instrumentCache;

    private final Map<String, Deque<MomentumCandidate.Candle>> dayCandles = new ConcurrentHashMap<>();
    private volatile LocalDate bufferDate = null;

    // Restart reload state
    private final Object bufferLock = new Object();             // guards buffer replace vs live append
    private final java.util.Set<String> backfillDone = ConcurrentHashMap.newKeySet();
    private final java.util.Set<String> backfillInFlight = ConcurrentHashMap.newKeySet();
    private final Map<String, Long> backfillFailAt = new ConcurrentHashMap<>();
    private static final long BACKFILL_RETRY_MS = 2 * 60_000;
    private static final java.time.LocalTime SESSION_OPEN = java.time.LocalTime.of(9, 15);
    private static final java.time.LocalTime SESSION_CLOSE = java.time.LocalTime.of(15, 30);

    // OB zones already used for an entry attempt today, keyed "SYMBOL|obTimestamp"
    // - a zone fires at most once, so the same retest can't be re-traded.
    private final java.util.Set<String> usedZones = ConcurrentHashMap.newKeySet();

    public record OrderBlockSignal(boolean zoneFound, boolean triggered, String direction,
                                   double zoneHigh, double zoneLow, double swingTarget,
                                   double atr, String zoneKey, String note) {
        static OrderBlockSignal none(String direction, String note) {
            return new OrderBlockSignal(false, false, direction, 0, 0, 0, 0, null, note);
        }
    }

    // ── Own candle buffer ────────────────────────────────────────────

    /** Same shared event stream every other strategy listens to. Wrapped
     *  so it can never throw back into the shared candle pipeline. */
    @EventListener
    public void onCandleComplete(CandleCompleteEvent event) {
        try {
            Candle c = event.getCandle();
            if (c == null || !"5minute".equals(c.getTimeframe())) return;
            // Only finished candles. PartialCandleProcessor publishes the still-forming candle
            // (complete=false) every 5 seconds on this same event; storing those snapshots as
            // candles filled the 80-candle buffer with ~12 copies per real candle, hiding the
            // day's order blocks and putting swing targets next to price (R near 0 / negative).
            if (!c.isComplete()) return;
            String symbol = c.getTradingSymbol();
            if (symbol == null || c.getOpen() == null || c.getHigh() == null || c.getLow() == null
                    || c.getClose() == null || c.getCandleTime() == null) return;

            resetIfNewDay();

            var candle = new MomentumCandidate.Candle(
                    c.getOpen().doubleValue(), c.getHigh().doubleValue(),
                    c.getLow().doubleValue(), c.getClose().doubleValue(),
                    c.getCandleTime().toString(), c.getVolume());
            synchronized (bufferLock) {
                Deque<MomentumCandidate.Candle> buf =
                        dayCandles.computeIfAbsent(symbol, k -> new ConcurrentLinkedDeque<>());
                // A reloaded buffer may already hold this exact candle (same IST minute) - replace, don't duplicate.
                var last = buf.peekLast();
                var key = istMinute(candle.timestamp());
                if (last != null && key != null && key.equals(istMinute(last.timestamp()))) buf.pollLast();
                buf.addLast(candle);
                while (buf.size() > MAX_CANDLES_PER_DAY) buf.pollFirst();
            }
        } catch (Exception e) {
            log.warn("[DUAL-ENTRY-CANDLE] Error buffering candle (non-fatal, shared pipeline unaffected): {}",
                    e.getMessage());
        }
    }

    /** Clears yesterday's buffers on the first use of a new day (same reset as before, now shared). */
    private void resetIfNewDay() {
        LocalDate today = LocalDate.now(IST);
        if (today.equals(bufferDate)) return;
        synchronized (bufferLock) {
            if (today.equals(bufferDate)) return;
            dayCandles.clear();
            usedZones.clear();
            backfillDone.clear();
            backfillFailAt.clear();
            bufferDate = today;
        }
    }

    public List<MomentumCandidate.Candle> getTodayCandles(String symbol) {
        resetIfNewDay();
        ensureBackfilled(symbol);
        Deque<MomentumCandidate.Candle> buf = dayCandles.get(symbol);
        return buf == null ? List.of() : new ArrayList<>(buf);
    }

    // ── Restart reload ───────────────────────────────────────────────
    //
    // The buffer lives only in memory, so after a mid-day restart it held only
    // the candles finished since the restart ("Only 4 candles today, need 14")
    // and Dual Entry was blind until ~70 minutes later. Once per symbol per day,
    // if the buffer holds fewer finished candles than the session so far should
    // have, today's finished 5-min candles are loaded from Kite and merged with
    // the live ones (keyed by IST minute; the live candle wins on a clash).
    // When the app has been running since the open the buffer is already
    // complete and NO Kite call is made - normal days are unchanged.

    private void ensureBackfilled(String symbol) {
        if (symbol == null || backfillDone.contains(symbol)) return;
        java.time.LocalDateTime nowIst = java.time.LocalDateTime.now(IST);
        java.time.LocalTime now = nowIst.toLocalTime();
        if (now.isBefore(SESSION_OPEN.plusMinutes(5))) return;   // nothing finished yet
        java.time.DayOfWeek dow = nowIst.getDayOfWeek();
        if (dow == java.time.DayOfWeek.SATURDAY || dow == java.time.DayOfWeek.SUNDAY) return; // no session
        java.time.LocalTime upTo = now.isAfter(SESSION_CLOSE) ? SESSION_CLOSE : now;
        int expected = (int) (java.time.Duration.between(SESSION_OPEN, upTo).toMinutes() / 5);
        Deque<MomentumCandidate.Candle> existing = dayCandles.get(symbol);
        if (existing != null && existing.size() >= expected - 1) { // complete (allow the candle just finishing)
            backfillDone.add(symbol);
            return;
        }
        Long failedAt = backfillFailAt.get(symbol);
        if (failedAt != null && System.currentTimeMillis() - failedAt < BACKFILL_RETRY_MS) return;
        if (!backfillInFlight.add(symbol)) return;                // another thread is already loading it
        try {
            Long token = instrumentCache.getToken("NSE", symbol);
            if (token == null) {
                backfillFailAt.put(symbol, System.currentTimeMillis());
                return;
            }
            java.time.LocalDateTime from = nowIst.toLocalDate().atTime(SESSION_OPEN);
            var data = kiteConnect.getHistoricalData(kiteDate(from), kiteDate(nowIst),
                    String.valueOf(token), "5minute", false, false);
            if (data == null || data.dataArrayList == null || data.dataArrayList.isEmpty()) {
                backfillFailAt.put(symbol, System.currentTimeMillis());
                return;
            }
            java.util.TreeMap<java.time.LocalDateTime, MomentumCandidate.Candle> merged = new java.util.TreeMap<>();
            for (var d : data.dataArrayList) {
                var key = istMinute(d.timeStamp);
                if (key == null || !key.toLocalDate().equals(nowIst.toLocalDate())) continue;
                if (key.plusMinutes(5).isAfter(nowIst)) continue;       // still forming - not a finished candle
                merged.put(key, new MomentumCandidate.Candle(d.open, d.high, d.low, d.close, d.timeStamp, d.volume));
            }
            int loaded = merged.size();
            synchronized (bufferLock) {
                if (!nowIst.toLocalDate().equals(bufferDate) && bufferDate != null) return; // day rolled over meanwhile
                Deque<MomentumCandidate.Candle> live = dayCandles.get(symbol);
                if (live != null) {
                    for (var c : live) {
                        var key = istMinute(c.timestamp());
                        if (key == null) {                      // unparseable live timestamp - keep live buffer as is
                            backfillDone.add(symbol);
                            return;
                        }
                        merged.put(key, c);
                    }
                }
                Deque<MomentumCandidate.Candle> rebuilt = new ConcurrentLinkedDeque<>(merged.values());
                while (rebuilt.size() > MAX_CANDLES_PER_DAY) rebuilt.pollFirst();
                dayCandles.put(symbol, rebuilt);
                if (bufferDate == null) bufferDate = nowIst.toLocalDate();
            }
            backfillDone.add(symbol);
            log.info("[DUAL-ENTRY-CANDLE] Restart reload: {} now has {} candles for today ({} loaded from Kite)",
                    symbol, dayCandles.get(symbol).size(), loaded);
        } catch (com.zerodhatech.kiteconnect.kitehttp.exceptions.KiteException | Exception e) {
            backfillFailAt.put(symbol, System.currentTimeMillis());
            log.warn("[DUAL-ENTRY-CANDLE] Restart reload failed for {} (retry in 2 min): {}", symbol,
                    e instanceof com.zerodhatech.kiteconnect.kitehttp.exceptions.KiteException ke ? ke.message : e.getMessage());
        } finally {
            backfillInFlight.remove(symbol);
        }
    }

    /**
     * IST wall-clock time -> Date for the Kite SDK. The SDK formats Dates as
     * "yyyy-MM-dd HH:mm:ss" in the JVM's default zone and Kite reads that text
     * as IST, so the Date must carry the IST wall-clock time in the JVM zone
     * (Railway runs in UTC). Same conversion as Rally's kiteDate().
     */
    static java.util.Date kiteDate(java.time.LocalDateTime istWallClock) {
        return java.util.Date.from(istWallClock.atZone(ZoneId.systemDefault()).toInstant());
    }

    /** Parses a candle timestamp in any of the formats seen (local, offset, +0530, Z) to an IST minute. */
    static java.time.LocalDateTime istMinute(String ts) {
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

    /** Simple average true range over the last {@code period} candles. */
    public double computeAtr(List<MomentumCandidate.Candle> candles, int period) {
        if (candles.size() < 2) return 0;
        int start = Math.max(1, candles.size() - period);
        double sum = 0;
        int n = 0;
        for (int i = start; i < candles.size(); i++) {
            var c = candles.get(i);
            double prevClose = candles.get(i - 1).close();
            double tr = Math.max(c.high() - c.low(),
                    Math.max(Math.abs(c.high() - prevClose), Math.abs(c.low() - prevClose)));
            sum += tr;
            n++;
        }
        return n > 0 ? sum / n : 0;
    }

    public void markZoneUsed(String zoneKey) {
        if (zoneKey != null) usedZones.add(zoneKey);
    }

    // ── Order Block detection ────────────────────────────────────────

    /** Evaluates the candidate's sector direction only (LONG for a green
     *  sector, SHORT for a red one) - trades with the sector, never against. */
    public OrderBlockSignal evaluateOrderBlock(MomentumCandidate candidate) {
        String symbol = candidate.getSymbol();
        String direction = candidate.getDirection();
        boolean isLong = "LONG".equals(direction);
        try {
            List<MomentumCandidate.Candle> candles = getTodayCandles(symbol);
            int minNeeded = config.getObBosLookback() + 4; // lookback + OB + 2 impulse + trigger
            if (candles.size() < minNeeded) {
                return OrderBlockSignal.none(direction, String.format(
                        "Only %d candles today, need %d", candles.size(), minNeeded));
            }

            double avgRange = candles.stream().mapToDouble(MomentumCandidate.Candle::range).average().orElse(0);
            double atr = computeAtr(candles, 14);
            if (avgRange <= 0 || atr <= 0) return OrderBlockSignal.none(direction, "No range data");

            int last = candles.size() - 1;               // latest completed candle = trigger candidate
            MomentumCandidate.Candle trigger = candles.get(last);

            // Most recent valid OB first. OB index i needs i+1, i+2 (impulse)
            // and at least the trigger candle after the impulse.
            for (int i = last - 3; i >= config.getObBosLookback(); i--) {
                MomentumCandidate.Candle ob = candles.get(i);
                MomentumCandidate.Candle imp1 = candles.get(i + 1);
                MomentumCandidate.Candle imp2 = candles.get(i + 2);

                boolean obColourOk = isLong ? ob.close() < ob.open() : ob.close() > ob.open();
                if (!obColourOk) continue;

                double minImpulseRange = avgRange * config.getObImpulseRangeMultiple();
                boolean impulseOk = isLong
                        ? imp1.close() > imp1.open() && imp2.close() > imp2.open()
                        : imp1.close() < imp1.open() && imp2.close() < imp2.open();
                impulseOk = impulseOk && imp1.range() >= minImpulseRange && imp2.range() >= minImpulseRange;
                if (!impulseOk) continue;

                List<MomentumCandidate.Candle> before = candles.subList(i - config.getObBosLookback(), i);
                boolean bos = isLong
                        ? Math.max(imp1.high(), imp2.high()) > before.stream().mapToDouble(MomentumCandidate.Candle::high).max().orElse(Double.MAX_VALUE)
                        : Math.min(imp1.low(), imp2.low()) < before.stream().mapToDouble(MomentumCandidate.Candle::low).min().orElse(0);
                if (!bos) continue;

                double zoneHigh = ob.high();
                double zoneLow = ob.low();
                String zoneKey = symbol + "|" + ob.timestamp();

                double stopLevel = isLong ? zoneLow - atr * config.getObStopAtrBuffer()
                        : zoneHigh + atr * config.getObStopAtrBuffer();

                // Still valid: no candle between the impulse and the trigger
                // has traded through the stop level (a broken order block is
                // dead). Touches that did not break it keep the zone alive,
                // so the first proper rejection candle can still trigger.
                boolean intact = true;
                for (int j = i + 3; j < last; j++) {
                    var c = candles.get(j);
                    if (isLong ? c.low() <= stopLevel : c.high() >= stopLevel) { intact = false; break; }
                }
                if (!intact) {
                    // Most recent qualifying OB is already broken - older OBs
                    // are further away, stop here.
                    return OrderBlockSignal.none(direction, String.format(
                            "Latest order block %.2f-%.2f already broken", zoneLow, zoneHigh));
                }

                // Swing target = the extreme of the move after the OB, up to the trigger.
                double swingTarget = isLong
                        ? candles.subList(i + 1, last).stream().mapToDouble(MomentumCandidate.Candle::high).max().orElse(zoneHigh)
                        : candles.subList(i + 1, last).stream().mapToDouble(MomentumCandidate.Candle::low).min().orElse(zoneLow);

                if (usedZones.contains(zoneKey)) {
                    return new OrderBlockSignal(true, false, direction, zoneHigh, zoneLow, swingTarget, atr, zoneKey,
                            "Order block already traded/attempted today");
                }

                // Trigger: latest candle wicks into the zone, holds the stop
                // level, closes beyond the zone midpoint and in its own
                // favourable half.
                double zoneMid = (zoneHigh + zoneLow) / 2.0;
                boolean touched = isLong ? trigger.low() <= zoneHigh : trigger.high() >= zoneLow;
                boolean held = isLong ? trigger.low() > stopLevel : trigger.high() < stopLevel;
                double tRange = trigger.range();
                double closeStrength = tRange > 0
                        ? (isLong ? (trigger.close() - trigger.low()) / tRange : (trigger.high() - trigger.close()) / tRange)
                        : 0;
                boolean rejection = (isLong ? trigger.close() > zoneMid : trigger.close() < zoneMid)
                        && closeStrength >= 0.5;

                if (touched && held && rejection) {
                    return new OrderBlockSignal(true, true, direction, zoneHigh, zoneLow, swingTarget, atr, zoneKey,
                            String.format("Fresh %s order block %.2f-%.2f retested, rejection close %.2f (strength %.2f)",
                                    isLong ? "bullish" : "bearish", zoneLow, zoneHigh, trigger.close(), closeStrength));
                }
                return new OrderBlockSignal(true, false, direction, zoneHigh, zoneLow, swingTarget, atr, zoneKey,
                        !touched ? String.format("Fresh order block %.2f-%.2f, waiting for price to return", zoneLow, zoneHigh)
                                : !held ? "Price traded through the order block - invalid"
                                : String.format("In zone but no rejection candle yet (close strength %.2f)", closeStrength));
            }
            return OrderBlockSignal.none(direction, "No order block with impulse + break of structure today");
        } catch (Exception e) {
            return OrderBlockSignal.none(direction, "Evaluation error: " + e.getMessage());
        }
    }
}