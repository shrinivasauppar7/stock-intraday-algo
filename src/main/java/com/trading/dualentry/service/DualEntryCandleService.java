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

    private final Map<String, Deque<MomentumCandidate.Candle>> dayCandles = new ConcurrentHashMap<>();
    private volatile LocalDate bufferDate = null;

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

            LocalDate today = LocalDate.now(IST);
            if (!today.equals(bufferDate)) {
                dayCandles.clear();
                usedZones.clear();
                bufferDate = today;
            }

            Deque<MomentumCandidate.Candle> buf =
                    dayCandles.computeIfAbsent(symbol, k -> new ConcurrentLinkedDeque<>());
            buf.addLast(new MomentumCandidate.Candle(
                    c.getOpen().doubleValue(), c.getHigh().doubleValue(),
                    c.getLow().doubleValue(), c.getClose().doubleValue(),
                    c.getCandleTime().toString(), c.getVolume()));
            while (buf.size() > MAX_CANDLES_PER_DAY) buf.pollFirst();
        } catch (Exception e) {
            log.warn("[DUAL-ENTRY-CANDLE] Error buffering candle (non-fatal, shared pipeline unaffected): {}",
                    e.getMessage());
        }
    }

    public List<MomentumCandidate.Candle> getTodayCandles(String symbol) {
        if (!LocalDate.now(IST).equals(bufferDate)) return List.of();
        Deque<MomentumCandidate.Candle> buf = dayCandles.get(symbol);
        return buf == null ? List.of() : new ArrayList<>(buf);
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