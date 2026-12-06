package com.trading.rallyday.engine;

import com.trading.rallyday.config.RallyDayConfig;
import com.trading.rallyday.data.RallyFlowSampler.BookSample;
import com.trading.rallyday.data.RallyFlowSampler.Minute;
import com.trading.rallyday.domain.RallyModels.Assessment;
import com.trading.rallyday.domain.RallyModels.Bar;
import com.trading.rallyday.domain.RallyModels.Baseline;
import com.trading.rallyday.domain.RallyModels.Gate;
import com.trading.rallyday.domain.RallyModels.QuoteSnap;
import com.trading.rallyday.domain.RallyModels.ScorePart;
import com.trading.rallyday.domain.RallyModels.Side;

import java.time.Duration;
import java.time.Instant;
import java.time.LocalTime;
import java.util.ArrayList;
import java.util.List;

/**
 * RallyAssessor - the 13 HARD GATES and the 9-part SCORE for one stock on one
 * side. Pure: every input is passed in, nothing is fetched, nothing changes,
 * so the result is deterministic and unit-testable.
 *
 * LAYER 1 - hard gates (all must pass):
 *   H1 Tradeable   H2 Liquidity   H3 Price   H4 Circuit room   H5 Move   H6 Relative volume
 *   H7 VWAP side   H8 Holding the open   H9 Near the day's extreme   H10 Trend (EMA20 vs EMA50)
 *   H11 Room to resistance/support   H12 Not held by another strategy
 *   H13 Total order book (whole-book total buy:sell >= 2.5 for a LONG, sell:buy >= 1.5 for a SHORT)
 * LAYER 2 - score 0-100 (only meaningful when every hard gate passes):
 *   Rvol 15 | Order flow 15 | Staircase 12 | Shallow pullbacks 12 | Strength vs market 12 |
 *   News 10 | First-hour breakout 8 | Order book 8 | Prior-day setup 8   (weights from config)
 */
public final class RallyAssessor {

    /** Everything one assessment needs. */
    public record Input(String symbol, Side side, QuoteSnap quote, Baseline baseline,
                        List<Bar> today, List<Bar> series, QuoteSnap nifty,
                        List<Minute> flowMinutes, List<BookSample> book,
                        boolean tradeable, String tradeableReason,
                        boolean heldElsewhere, String holder,
                        boolean sectorAligned, boolean positiveNews, String newsHeadline,
                        LocalTime now, LocalTime marketOpen) {}

    private final RallyDayConfig cfg;

    public RallyAssessor(RallyDayConfig cfg) { this.cfg = cfg; }

    /** Cheap pre-check used to build the shortlist (H1-H6 only, no bars needed). */
    public List<Gate> preGates(Input in) {
        List<Gate> g = new ArrayList<>();
        boolean isLong = in.side() == Side.LONG;
        QuoteSnap q = in.quote();
        Baseline b = in.baseline();

        g.add(new Gate("H1 Tradeable intraday", in.tradeable(), in.tradeableReason()));

        boolean liquid = b != null && b.avgTurnover20() >= cfg.getMinTurnoverCr() * 1e7;
        g.add(new Gate("H2 Liquidity", liquid, b == null ? "Daily history not loaded yet"
                : String.format("Avg turnover Rs.%.1f Cr (need %.0f)", b.avgTurnover20() / 1e7, cfg.getMinTurnoverCr())));

        boolean priceOk = q.ltp() >= cfg.getMinPrice() && q.ltp() <= cfg.getMaxPrice();
        g.add(new Gate("H3 Price range", priceOk, String.format("Rs.%.2f", q.ltp())));

        double circuit = isLong ? q.upperCircuit() : q.lowerCircuit();
        double circuitRoomPct = circuit > 0 ? Math.abs(circuit - q.ltp()) / q.ltp() * 100 : 100;
        g.add(new Gate("H4 Circuit room", circuitRoomPct > cfg.getMinCircuitRoomPct(),
                circuit > 0 ? String.format("%.1f%% to circuit %.2f", circuitRoomPct, circuit) : "No circuit band"));

        double move = q.movePct();
        boolean moveOk = isLong ? move >= cfg.getMinMovePct() : move <= -cfg.getMinMovePct();
        g.add(new Gate("H5 Moving", moveOk, String.format("%+.2f%% from previous close", move)));

        double rvol = rvol(in);
        g.add(new Gate("H6 Relative volume", rvol >= cfg.getMinRvol(), String.format("%.1fx normal for this time", rvol)));
        return g;
    }

    public double rvol(Input in) {
        Baseline b = in.baseline();
        if (b == null || b.avgVol20() <= 0) return 0;
        long mins = Math.max(1, Duration.between(in.marketOpen(), in.now()).toMinutes());
        return in.quote().volume() / (b.avgVol20() * RallyIndicators.expectedVolumeFraction(mins));
    }

    /** Full assessment: all 13 gates + score. */
    public Assessment assess(Input in) {
        boolean isLong = in.side() == Side.LONG;
        QuoteSnap q = in.quote();
        List<Gate> gates = new ArrayList<>(preGates(in));
        List<Bar> today = in.today();
        double atr5 = RallyIndicators.atr(in.series(), 14);

        // H7 VWAP side (now) and time on that side since the open
        double timeSide = RallyIndicators.timeOnVwapSide(today, isLong);
        boolean sideNow = q.vwap() > 0 && (isLong ? q.ltp() > q.vwap() : q.ltp() < q.vwap());
        boolean h7 = sideNow && today.size() >= 3 && !Double.isNaN(timeSide) && timeSide >= cfg.getMinTimeAboveVwap();
        gates.add(new Gate("H7 VWAP control", h7, today.size() < 3 ? "Waiting for intraday bars"
                : String.format("%s VWAP %.2f now, %.0f%% of the time", sideNow ? (isLong ? "Above" : "Below") : (isLong ? "Below" : "Above"),
                q.vwap(), Double.isNaN(timeSide) ? 0 : timeSide * 100)));

        // H8 Holding the open
        // Trend-day open: price has not gone back beyond the open by more than a small amount -
        // the larger of holdOpenAtr x 5-min ATR or holdOpenRangePct of today's range (the open sits
        // in the bottom 20% of the day's range for a LONG). 0.3 ATR alone rejects almost every stock
        // that ticks below its open in the first minute.
        double beyondOpen = isLong ? q.open() - q.low() : q.high() - q.open();
        double holdLimit = Math.max(cfg.getHoldOpenAtr() * atr5, cfg.getHoldOpenRangePct() * (q.high() - q.low()));
        boolean h8 = atr5 > 0 && beyondOpen <= holdLimit;
        gates.add(new Gate("H8 Holding the open", h8, atr5 <= 0 ? "ATR not available yet"
                : String.format("Went %.2f beyond the open (limit %.2f)", Math.max(0, beyondOpen), holdLimit)));

        // H9 Near the day's extreme
        double range = q.high() - q.low();
        double pos = range > 0 ? (q.ltp() - q.low()) / range : 0.5;
        boolean h9 = isLong ? pos >= cfg.getMinRangePosition() : pos <= 1 - cfg.getMinRangePosition();
        gates.add(new Gate("H9 Near the day's " + (isLong ? "high" : "low"), h9,
                String.format("At %.0f%% of today's range", pos * 100)));

        // H10 Trend
        double e20 = RallyIndicators.ema(in.series(), 20), e50 = RallyIndicators.ema(in.series(), 50);
        boolean h10 = !Double.isNaN(e20) && !Double.isNaN(e50) && (isLong ? e20 > e50 : e20 < e50);
        gates.add(new Gate("H10 Trend (5m EMA20 vs EMA50)", h10, Double.isNaN(e50) ? "Not enough bars for EMA50"
                : String.format("EMA20 %.2f vs EMA50 %.2f", e20, e50)));

        // H11 Room to the nearest resistance (LONG) / support (SHORT) and to the circuit
        double estRisk = atr5 * cfg.getRoomEstRiskAtr();
        double obstacle = nearestObstacle(in);
        double room = Double.isInfinite(obstacle) ? Double.POSITIVE_INFINITY
                : (isLong ? obstacle - q.ltp() : q.ltp() - obstacle) / Math.max(estRisk, 1e-9);
        boolean h11 = estRisk > 0 && room >= cfg.getMinRoomR();
        gates.add(new Gate("H11 Room to run", h11, estRisk <= 0 ? "ATR not available yet"
                : Double.isInfinite(room) ? "Clear sky - no resistance or circuit nearby"
                : String.format("%.1fR to %.2f (need %.1fR)", room, obstacle, cfg.getMinRoomR())));

        // H12 Not held elsewhere
        gates.add(new Gate("H12 Not held by another strategy", !in.heldElsewhere(),
                in.heldElsewhere() ? "Held by " + in.holder() : "Free"));

        // H13 Total order book: whole-book total quantity on our side vs the other side,
        // over the last 5 minutes - at/above the side's minimum ratio overall AND in most samples.
        double minBook = isLong ? cfg.getTotalBookMinRatioLong() : cfg.getTotalBookMinRatioShort();
        BookRatio br = bookRatio(in.book(), isLong, minBook);
        boolean h13 = br.samples() >= cfg.getTotalBookMinSamples() && br.ratio() >= minBook
                && br.persistence() >= cfg.getTotalBookMinPersistence();
        gates.add(new Gate("H13 Total order book", h13, br.samples() < cfg.getTotalBookMinSamples()
                ? String.format("Collecting total buy/sell quantity (%d of %d samples)", br.samples(), cfg.getTotalBookMinSamples())
                : String.format("Total %s %.2f:1 (need %.1f), at/above it %.0f%% of 5 min (need %.0f%%)",
                isLong ? "buy:sell" : "sell:buy", br.ratio(), minBook, br.persistence() * 100,
                cfg.getTotalBookMinPersistence() * 100)));

        String firstFail = gates.stream().filter(x -> !x.pass()).map(Gate::name).findFirst().orElse(null);
        boolean allPass = firstFail == null;
        List<ScorePart> parts = score(in, atr5);
        double total = parts.stream().mapToDouble(ScorePart::points).sum();
        return new Assessment(in.symbol(), in.side(), q.movePct(), rvol(in), q.ltp(), gates, allPass, firstFail,
                Math.round(total * 10) / 10.0, parts, atr5, Instant.now());
    }

    /** Nearest 20-day/52-week extreme or circuit limit beyond price; +/-Infinity if none. */
    double nearestObstacle(Input in) {
        boolean isLong = in.side() == Side.LONG;
        double p = in.quote().ltp();
        double best = isLong ? Double.POSITIVE_INFINITY : Double.NEGATIVE_INFINITY;
        List<Double> cands = new ArrayList<>();
        if (in.baseline() != null) {
            cands.add(isLong ? in.baseline().high20() : in.baseline().low20());
            cands.add(isLong ? in.baseline().high52w() : in.baseline().low52w());
        }
        double circuit = isLong ? in.quote().upperCircuit() : in.quote().lowerCircuit();
        if (circuit > 0) cands.add(circuit);
        for (double c : cands) {
            if (isLong && c > p && c < best) best = c;
            if (!isLong && c < p && c > best) best = c;
        }
        return best;
    }

    // ── LAYER 2: score ───────────────────────────────────────────────

    List<ScorePart> score(Input in, double atr5) {
        boolean isLong = in.side() == Side.LONG;
        QuoteSnap q = in.quote();
        List<ScorePart> parts = new ArrayList<>();

        double rv = rvol(in);
        add(parts, "Relative volume", RallyIndicators.scale(rv, cfg.getMinRvol(), 5.0), cfg.getWeightRvol(),
                String.format("%.1fx", rv));

        // Order flow: of the last 5 completed minutes, how many had delta our way; and total delta share
        List<Minute> fm = in.flowMinutes();
        double flowRaw = 0;
        String flowWhy = "Collecting order flow";
        if (fm.size() >= 5) {
            List<Minute> last5 = fm.subList(fm.size() - 5, fm.size());
            int ours = 0;
            long d = 0, v = 0;
            for (Minute m : last5) { if (isLong ? m.delta() > 0 : m.delta() < 0) ours++; d += m.delta(); v += m.volume(); }
            double share = v > 0 ? (isLong ? d : -d) / (double) v : 0;
            flowRaw = ours >= 4 && share >= 0.15 ? 100 : ours >= 3 ? 60 : 0;
            flowWhy = String.format("%d of 5 minutes %s, delta %.0f%% of volume", ours, isLong ? "buy-led" : "sell-led", share * 100);
        }
        add(parts, "Order flow", flowRaw, cfg.getWeightFlow(), flowWhy);

        List<Bar> fifteen = RallyIndicators.fifteenMinute(in.today());
        int stairs = RallyIndicators.staircaseCount(fifteen, isLong);
        double stairRaw = fifteen.size() < 2 ? 0 : stairs >= 4 ? 100 : stairs == 3 ? 75 : stairs == 2 ? 40 : 0;
        add(parts, "Staircase (15m)", stairRaw, cfg.getWeightStaircase(),
                fifteen.size() < 2 ? "Not enough 15-min bars" : stairs + " of the last 4 bars");

        double pb = RallyIndicators.maxPullbackFraction(in.today(), q.open(), isLong);
        double pbRaw = Double.isNaN(pb) ? 0 : pb <= 0.25 ? 100 : pb <= 0.38 ? 70 : pb <= 0.50 ? 30 : 0;
        add(parts, "Shallow pullbacks", pbRaw, cfg.getWeightPullback(),
                Double.isNaN(pb) ? "No move yet" : String.format("Deepest pullback %.0f%% of the move", pb * 100));

        double niftyMove = in.nifty() != null ? in.nifty().movePct() : 0;
        double rel = isLong ? q.movePct() - niftyMove : niftyMove - q.movePct();
        double relRaw = RallyIndicators.scale(rel, 0, 3.0) * (in.sectorAligned() ? 1.0 : 0.5);
        add(parts, "Strength vs market", relRaw, cfg.getWeightRelStrength(),
                String.format("%+.2f%% vs Nifty%s", rel, in.sectorAligned() ? "" : " (sector against - halved)"));

        add(parts, "News", in.positiveNews() ? 100 : 0, cfg.getWeightNews(),
                in.positiveNews() ? in.newsHeadline() : "No fresh news in this direction");

        double[] ib = RallyIndicators.initialBalance(in.today());
        double ibRaw = 0;
        String ibWhy = "First-hour range not formed yet";
        if (ib != null && ib[0] > ib[1]) {
            double width = ib[0] - ib[1];
            double ext = isLong ? (q.ltp() - ib[0]) / width : (ib[1] - q.ltp()) / width;
            ibRaw = ext >= 0.5 ? 100 : ext > 0 ? 60 : 0;
            ibWhy = String.format("%.2fx the range beyond it", Math.max(0, ext));
        }
        add(parts, "First-hour breakout", ibRaw, cfg.getWeightIbBreakout(), ibWhy);

        // Order book score: TOTAL buy/sell quantity only (top-5 levels no longer used).
        // 0 at the H13 minimum ratio, full points at minimum + 1.5 (LONG 2.5 -> 4.0, SHORT 1.5 -> 3.0),
        // scaled by how much of the 5 minutes it held at/above the minimum.
        double minBook = isLong ? cfg.getTotalBookMinRatioLong() : cfg.getTotalBookMinRatioShort();
        BookRatio br = bookRatio(in.book(), isLong, minBook);
        double bookRaw = br.samples() == 0 ? 0 : RallyIndicators.scale(br.ratio(), minBook, minBook + 1.5) * br.persistence();
        String bookWhy = br.samples() == 0 ? "No total buy/sell quantity yet"
                : String.format("Total %s %.2f:1, at/above %.1f %.0f%% of 5 min", isLong ? "buy:sell" : "sell:buy",
                br.ratio(), minBook, br.persistence() * 100);
        add(parts, "Order book", bookRaw, cfg.getWeightBook(), bookWhy);

        double priorRaw = 0;
        String priorWhy = "No daily history";
        Baseline b = in.baseline();
        if (b != null && b.dailyAtr14() > 0) {
            double prevRange = b.prevHigh() - b.prevLow();
            boolean narrow = prevRange < 0.7 * b.dailyAtr14();
            double loc = prevRange > 0 ? (b.prevClose() - b.prevLow()) / prevRange : 0.5;
            boolean closedRight = isLong ? loc >= 0.75 : loc <= 0.25;
            priorRaw = (narrow ? 50 : 0) + (closedRight ? 50 : 0);
            priorWhy = (narrow ? "Narrow range yesterday" : "Normal range yesterday") + ", closed at "
                    + Math.round(loc * 100) + "% of its range";
        }
        add(parts, "Prior-day setup", priorRaw, cfg.getWeightPriorDay(), priorWhy);
        return parts;
    }

    /** Whole-book ratio over the samples: ours/theirs from summed quantities, and share of samples >= minRatio. */
    record BookRatio(double ratio, double persistence, int samples) {}

    static BookRatio bookRatio(List<BookSample> book, boolean isLong, double minRatio) {
        if (book == null || book.isEmpty()) return new BookRatio(0, 0, 0);
        long oursSum = 0, theirsSum = 0;
        int atOrAbove = 0;
        for (BookSample s : book) {
            long ours = isLong ? s.bidQty() : s.askQty(), theirs = isLong ? s.askQty() : s.bidQty();
            oursSum += ours;
            theirsSum += theirs;
            if (ours > 0 && (theirs <= 0 || (double) ours / theirs >= minRatio)) atOrAbove++;
        }
        double ratio = theirsSum > 0 ? (double) oursSum / theirsSum : (oursSum > 0 ? 99 : 0);
        return new BookRatio(ratio, (double) atOrAbove / book.size(), book.size());
    }

    private static void add(List<ScorePart> parts, String name, double raw, double weight, String why) {
        double r = Math.max(0, Math.min(100, raw));
        parts.add(new ScorePart(name, Math.round(r), weight, Math.round(r * weight / 100.0 * 10) / 10.0, why));
    }
}