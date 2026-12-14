package com.trading.rallyday.engine;

import com.trading.rallyday.domain.RallyModels.Bar;

import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.List;

/**
 * Pure calculations on bars - no state, no I/O, so every function is
 * deterministic and unit-testable. LONG/SHORT handled by the isLong flag.
 */
public final class RallyIndicators {

    private RallyIndicators() {}

    /** Bars whose start date is {@code day}, in order. */
    public static List<Bar> onDay(List<Bar> bars, LocalDate day) {
        List<Bar> out = new ArrayList<>();
        for (Bar b : bars) if (b.start().toLocalDate().equals(day)) out.add(b);
        return out;
    }

    /** Exponential moving average of closes (seeded with the SMA of the first {@code period}). NaN if too few bars. */
    public static double ema(List<Bar> bars, int period) {
        if (bars.size() < period) return Double.NaN;
        double sma = 0;
        for (int i = 0; i < period; i++) sma += bars.get(i).close();
        double ema = sma / period;
        double k = 2.0 / (period + 1);
        for (int i = period; i < bars.size(); i++) ema = bars.get(i).close() * k + ema * (1 - k);
        return ema;
    }

    /** Average true range over the last {@code period} bars (0 if fewer than 2 bars). */
    public static double atr(List<Bar> bars, int period) {
        if (bars.size() < 2) return 0;
        double sum = 0;
        int n = 0;
        for (int i = Math.max(1, bars.size() - period); i < bars.size(); i++) {
            Bar c = bars.get(i);
            double pc = bars.get(i - 1).close();
            sum += Math.max(c.high() - c.low(), Math.max(Math.abs(c.high() - pc), Math.abs(c.low() - pc)));
            n++;
        }
        return n > 0 ? sum / n : 0;
    }

    /**
     * Share of today's bars that closed on the trade side of the running
     * (cumulative) VWAP at that bar. Returns NaN with no volume.
     */
    public static double timeOnVwapSide(List<Bar> today, boolean isLong) {
        double pv = 0, v = 0;
        int counted = 0, onSide = 0;
        for (Bar b : today) {
            pv += (b.high() + b.low() + b.close()) / 3.0 * b.volume();
            v += b.volume();
            if (v <= 0) continue;
            double vwap = pv / v;
            counted++;
            if (isLong ? b.close() > vwap : b.close() < vwap) onSide++;
        }
        return counted == 0 ? Double.NaN : (double) onSide / counted;
    }

    /**
     * Groups today's 5-min bars into COMPLETED 15-min bars (09:15-09:30, ...).
     * A 15-min group is complete only when all three 5-min bars are present.
     */
    public static List<Bar> fifteenMinute(List<Bar> today) {
        List<Bar> out = new ArrayList<>();
        int i = 0;
        while (i < today.size()) {
            Bar first = today.get(i);
            LocalDateTime slotStart = slotStart(first.start());
            List<Bar> group = new ArrayList<>();
            while (i < today.size() && slotStart(today.get(i).start()).equals(slotStart)) group.add(today.get(i++));
            if (group.size() < 3) continue; // still forming (or a gap) - not a completed 15-min bar
            double hi = Double.NEGATIVE_INFINITY, lo = Double.POSITIVE_INFINITY;
            long vol = 0;
            for (Bar g : group) { hi = Math.max(hi, g.high()); lo = Math.min(lo, g.low()); vol += g.volume(); }
            out.add(new Bar(slotStart, group.get(0).open(), hi, lo, group.get(group.size() - 1).close(), vol));
        }
        return out;
    }

    private static LocalDateTime slotStart(LocalDateTime t) {
        int minutesFromOpen = (t.getHour() * 60 + t.getMinute()) - (9 * 60 + 15);
        int slot = Math.floorDiv(minutesFromOpen, 15);
        return t.toLocalDate().atTime(9, 15).plusMinutes(slot * 15L);
    }

    /** Of the last 4 completed 15-min bars, how many made a higher high AND higher low (LONG) / mirror (SHORT). */
    public static int staircaseCount(List<Bar> fifteen, boolean isLong) {
        int count = 0;
        int from = Math.max(1, fifteen.size() - 4);
        for (int i = from; i < fifteen.size(); i++) {
            Bar p = fifteen.get(i - 1), c = fifteen.get(i);
            boolean ok = isLong ? c.high() > p.high() && c.low() > p.low() : c.low() < p.low() && c.high() < p.high();
            if (ok) count++;
        }
        return count;
    }

    /**
     * Stop-loss distance as a fraction of the price, by price band - the AI engine's
     * price-tiered model (same table as AiRiskAssessmentEngine and Momentum's computeSlPct),
     * re-implemented here so Rally stays independent of the other strategies' code.
     */
    public static double priceTierStopPct(double price) {
        if      (price <= 130)  return 0.020;  // 2.0%
        else if (price <= 170)  return 0.017;  // 1.7%
        else if (price <= 200)  return 0.013;  // 1.3%
        else if (price <= 400)  return 0.010;  // 1.0%
        else if (price <= 700)  return 0.007;  // 0.7%
        else if (price <= 1200) return 0.006;  // 0.6%
        else                    return 0.005;  // 0.5%
    }

    /** A pullback is only measured once the move from the open is at least this fraction of the open price. */
    static final double PULLBACK_MIN_MOVE_FRACTION = 0.0075; // 0.75% = half of the 1.5% "Moving" gate

    /**
     * Deepest pullback of the move from the open, as a fraction of the move
     * at that point (0 = no pullback, 1 = gave it all back). NaN if the move
     * never reached PULLBACK_MIN_MOVE_FRACTION of the open.
     *
     * Each bar is measured against the extreme of the bars BEFORE it, so a
     * bar's own high-low range is not counted as a pullback, and nothing is
     * measured while the move is still tiny (a normal first-minutes candle
     * against a move of a few paise used to read as a 100% pullback, which
     * gave every stock 0 for this score).
     */
    public static double maxPullbackFraction(List<Bar> today, double open, boolean isLong) {
        double minMove = open * PULLBACK_MIN_MOVE_FRACTION;
        double extreme = open, worst = 0;
        boolean moved = false;
        for (Bar b : today) {
            double move = isLong ? extreme - open : open - extreme;   // move up to the previous bar
            if (move > 0 && move >= minMove) {
                moved = true;
                double back = isLong ? extreme - b.low() : b.high() - extreme;
                if (back > 0) worst = Math.max(worst, back / move);
            }
            extreme = isLong ? Math.max(extreme, b.high()) : Math.min(extreme, b.low());
        }
        return moved ? Math.min(worst, 1.0) : Double.NaN;
    }

    /** First-hour (12 x 5-min) range; before that the first 30 minutes (6 bars). Null if not enough bars. */
    public static double[] initialBalance(List<Bar> today) {
        int n = today.size() >= 12 ? 12 : today.size() >= 6 ? 6 : 0;
        if (n == 0) return null;
        double hi = Double.NEGATIVE_INFINITY, lo = Double.POSITIVE_INFINITY;
        for (int i = 0; i < n; i++) { hi = Math.max(hi, today.get(i).high()); lo = Math.min(lo, today.get(i).low()); }
        return new double[]{hi, lo};
    }

    /**
     * Most recent INTACT order block on today's 5-min bars (LONG: last red bar
     * before two strong green bars whose high breaks the prior 10 bars' high;
     * SHORT mirror). Intact = no later bar CLOSED beyond the far side.
     * Returns {zoneLow, zoneHigh} or null.
     */
    public static double[] orderBlock(List<Bar> today, boolean isLong) {
        if (today.size() < 14) return null;
        double avgRange = today.stream().mapToDouble(Bar::range).average().orElse(0);
        if (avgRange <= 0) return null;
        for (int i = today.size() - 3; i >= 10; i--) {
            Bar ob = today.get(i), a = today.get(i + 1), b = today.get(i + 2);
            boolean colour = isLong ? ob.close() < ob.open() : ob.close() > ob.open();
            boolean impulse = isLong
                    ? a.close() > a.open() && b.close() > b.open()
                    : a.close() < a.open() && b.close() < b.open();
            impulse = impulse && a.range() >= 1.5 * avgRange && b.range() >= 1.5 * avgRange;
            if (!colour || !impulse) continue;
            double priorExtreme = isLong ? Double.NEGATIVE_INFINITY : Double.POSITIVE_INFINITY;
            for (int j = i - 10; j < i; j++) {
                priorExtreme = isLong ? Math.max(priorExtreme, today.get(j).high()) : Math.min(priorExtreme, today.get(j).low());
            }
            boolean bos = isLong ? Math.max(a.high(), b.high()) > priorExtreme : Math.min(a.low(), b.low()) < priorExtreme;
            if (!bos) continue;
            boolean broken = false;
            for (int j = i + 3; j < today.size() && !broken; j++) {
                broken = isLong ? today.get(j).close() < ob.low() : today.get(j).close() > ob.high();
            }
            if (!broken) return new double[]{ob.low(), ob.high()};
            // broken - keep looking for an older block that is still intact
        }
        return null;
    }

    /** Expected share of the full day's volume done by {@code minutesSinceOpen} (opening-weighted). */
    public static double expectedVolumeFraction(long minutesSinceOpen) {
        long m = Math.max(1, Math.min(375, minutesSinceOpen));
        double f = m <= 15 ? 0.10 * m / 15.0 : 0.10 + 0.90 * (m - 15) / 360.0;
        return Math.max(0.02, Math.min(1.0, f));
    }

    /** Linear map of x from [x0, x1] to [0, 100], clamped. */
    public static double scale(double x, double x0, double x1) {
        if (Double.isNaN(x)) return 0;
        if (x1 == x0) return x >= x1 ? 100 : 0;
        return Math.max(0, Math.min(100, (x - x0) / (x1 - x0) * 100.0));
    }
}