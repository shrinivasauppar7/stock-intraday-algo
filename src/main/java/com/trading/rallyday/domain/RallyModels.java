package com.trading.rallyday.domain;

import java.time.Instant;
import java.time.LocalDateTime;
import java.util.List;
import java.util.Map;

/** Immutable data types used across the Rally of the Day strategy. */
public final class RallyModels {

    private RallyModels() {}

    public enum Side { LONG, SHORT }

    /** One Kite quote snapshot. prevClose = ohlc.close; vwap = exchange average price. */
    public record QuoteSnap(String symbol, double ltp, double open, double high, double low, double prevClose,
                            double volume, double vwap, double buyQty, double sellQty,
                            double upperCircuit, double lowerCircuit, Instant at) {
        public double movePct() { return prevClose > 0 ? (ltp - prevClose) / prevClose * 100.0 : 0; }
    }

    /** Daily-candle baselines (completed days only, today excluded). */
    public record Baseline(double avgVol20, double avgTurnover20, double high20, double low20,
                           double high52w, double low52w, double prevHigh, double prevLow,
                           double prevClose, double dailyAtr14) {}

    /** One OHLCV bar. */
    public record Bar(LocalDateTime start, double open, double high, double low, double close, long volume) {
        public double range() { return high - low; }
    }

    /** Result of one hard gate or entry gate. */
    public record Gate(String name, boolean pass, String reason) {}

    /** One score component: raw 0-100, weight %, weighted points, explanation. */
    public record ScorePart(String name, double raw, double weight, double points, String reason) {}

    /** Full assessment of one stock on one side at one moment. */
    public record Assessment(String symbol, Side side, double movePct, double rvol, double ltp,
                             List<Gate> gates, boolean allHardPass, String firstFailure,
                             double score, List<ScorePart> parts, double atr5, Instant at) {}

    /** Entry signal on the locked pick. */
    public record EntrySignal(String levelName, double level, String absorptionNote, String flipNote,
                              double pullbackExtreme, String key) {}

    /** Snapshot of entry-gate results for the dashboard. */
    public record EntryStatus(String symbol, Side side, List<Gate> gates, Instant at) {}

    public static Map<String, Object> gateMap(Gate g) {
        return Map.of("name", g.name(), "pass", g.pass(), "reason", g.reason() == null ? "" : g.reason());
    }
}