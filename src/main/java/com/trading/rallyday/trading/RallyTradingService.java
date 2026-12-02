package com.trading.rallyday.trading;

import com.trading.rallyday.config.RallyDayConfig;
import com.trading.rallyday.data.RallyFlowSampler;
import com.trading.rallyday.data.RallyMarketData;
import com.trading.rallyday.domain.RallyModels.Assessment;
import com.trading.rallyday.domain.RallyModels.Bar;
import com.trading.rallyday.domain.RallyModels.EntrySignal;
import com.trading.rallyday.domain.RallyModels.EntryStatus;
import com.trading.rallyday.domain.RallyModels.Gate;
import com.trading.rallyday.domain.RallyModels.QuoteSnap;
import com.trading.rallyday.domain.RallyModels.Side;
import com.trading.rallyday.domain.RallyTrade;
import com.trading.rallyday.engine.RallyIndicators;
import com.trading.rallyday.engine.RallySelectionService;
import com.trading.rallyday.repository.RallyCapitalRepository;
import com.trading.rallyday.repository.RallyTradeRepository;
import com.trading.shared.risk.AccountMarginGuard;
import com.trading.shared.risk.CrossStrategyPositionRegistry;
import com.zerodhatech.kiteconnect.KiteConnect;
import com.zerodhatech.kiteconnect.kitehttp.exceptions.KiteException;
import com.zerodhatech.kiteconnect.utils.Constants;
import com.zerodhatech.models.MarginCalculationData;
import com.zerodhatech.models.MarginCalculationParams;
import com.zerodhatech.models.Order;
import com.zerodhatech.models.OrderParams;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;

import java.math.BigDecimal;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/**
 * RallyTradingService - entry detection, entry gates, live MIS orders and
 * trade management for Rally of the Day.
 *
 * ENTRY (on the day's locked pick, LONG; SHORT mirrored):
 *   E1 Pullback level  - VWAP, 5-min EMA20, first-hour high (once above it) or a fresh order block
 *   E2 Absorption      - heavy selling at that level fails to break it
 *   E3 Delta flip      - then a minute where buyers clearly take control, closing above the level
 *   E4 No chasing      - price within maxChaseAtr x 5-min ATR of VWAP
 *   E5 Trend valid     - the stock still passes all 12 hard gates right now
 *   E6 Room            - next resistance / circuit >= minRoomR x the real risk
 *   E7 Order-book veto - blocked only if sellers dominate >= 3:1 in >= 80% of 5 min AND delta agrees
 *   E8 Risk & size     - stop below the pullback low - 0.3 ATR; qty = riskPct of capital / risk
 *   E9 Margin          - Zerodha's real margin API
 *   E10 Fresh price    - re-fetched price has not reversed >= 30% of the risk
 * (limits - 3 entries per stock, 14:30 cut-off, -2R daily stop - are checked by the scheduler)
 *
 * MANAGEMENT: stop -> at +1.5R stop to breakeven -> at +2R book 30% and trail
 * the rest behind the last completed 15-min bar -> forced exit at 15:15.
 */
@Service
public class RallyTradingService {

    private static final Logger log = LoggerFactory.getLogger(RallyTradingService.class);
    private static final long LEVEL_COOLDOWN_MS = 10 * 60_000;

    private final KiteConnect kite;
    private final RallyDayConfig cfg;
    private final RallyMarketData data;
    private final RallyFlowSampler flow;
    private final RallySelectionService selection;
    private final RallyTradeRepository repo;
    private final RallyCapitalRepository capital;
    private final AccountMarginGuard margin;
    private final CrossStrategyPositionRegistry registry;

    private final Map<Side, EntryStatus> entryStatus = new ConcurrentHashMap<>();
    private final Map<String, Long> levelCooldown = new ConcurrentHashMap<>();

    public RallyTradingService(KiteConnect kite, RallyDayConfig cfg, RallyMarketData data, RallyFlowSampler flow,
                               RallySelectionService selection, RallyTradeRepository repo,
                               RallyCapitalRepository capital, AccountMarginGuard margin,
                               CrossStrategyPositionRegistry registry) {
        this.kite = kite;
        this.cfg = cfg;
        this.data = data;
        this.flow = flow;
        this.selection = selection;
        this.repo = repo;
        this.capital = capital;
        this.margin = margin;
        this.registry = registry;
    }

    public Map<Side, EntryStatus> entryStatus() { return Map.copyOf(entryStatus); }

    /** Called by the scheduler at the day change. */
    public void resetDay() {
        entryStatus.clear();
        levelCooldown.clear();
    }

    // ── Entry detection ─────────────────────────────────────────────

    /** Candidate pullback levels below price (LONG) / above price (SHORT), nearest first. */
    List<double[]> levels(Side side, QuoteSnap q, List<Bar> today, List<Bar> series, List<String> names) {
        boolean isLong = side == Side.LONG;
        List<double[]> out = new ArrayList<>();
        List<String> n = new ArrayList<>();
        if (q.vwap() > 0) { out.add(new double[]{q.vwap()}); n.add("VWAP"); }
        double e20 = RallyIndicators.ema(series, 20);
        if (!Double.isNaN(e20)) { out.add(new double[]{e20}); n.add("EMA20"); }
        double[] ib = RallyIndicators.initialBalance(today);
        if (ib != null && today.size() >= 12) {
            if (isLong && q.ltp() > ib[0]) { out.add(new double[]{ib[0]}); n.add("FIRST_HOUR_HIGH"); }
            if (!isLong && q.ltp() < ib[1]) { out.add(new double[]{ib[1]}); n.add("FIRST_HOUR_LOW"); }
        }
        double[] ob = RallyIndicators.orderBlock(today, isLong);
        if (ob != null) { out.add(new double[]{isLong ? ob[1] : ob[0]}); n.add("ORDER_BLOCK"); }
        // keep only levels on the support (LONG) / resistance (SHORT) side of price, nearest first
        List<Integer> idx = new ArrayList<>();
        for (int i = 0; i < out.size(); i++) {
            double lv = out.get(i)[0];
            if (isLong ? lv < q.ltp() : lv > q.ltp()) idx.add(i);
        }
        idx.sort(Comparator.comparingDouble(i -> Math.abs(q.ltp() - out.get(i)[0])));
        List<double[]> sorted = new ArrayList<>();
        for (int i : idx) { sorted.add(out.get(i)); names.add(n.get(i)); }
        return sorted;
    }

    /** First level with absorption + flip, or null. Records E1-E3 for the dashboard when nothing fires. */
    public EntrySignal findEntry(String symbol, Side side, Assessment a) {
        QuoteSnap q = data.quote(symbol);
        if (q == null || a == null || a.atr5() <= 0) return null;
        boolean isLong = side == Side.LONG;
        List<String> names = new ArrayList<>();
        List<double[]> lv = levels(side, q, data.today(symbol), data.series(symbol), names);
        String lastNote = lv.isEmpty() ? "No pullback level on the right side of price" : null;
        for (int i = 0; i < lv.size(); i++) {
            double level = lv.get(i)[0];
            String name = names.get(i);
            String key = symbol + "|" + name;
            Long cool = levelCooldown.get(key);
            if (cool != null && System.currentTimeMillis() - cool < LEVEL_COOLDOWN_MS) continue;
            RallyFlowSampler.FlowCheck fc = flow.checkAbsorptionFlip(symbol, isLong, level, a.atr5() * cfg.getAbsorbNearLevelAtr());
            if (fc.absorption() && fc.flip()) {
                List<RallyFlowSampler.Minute> mins = flow.completedMinutes(symbol);
                double extreme = level;
                for (int j = Math.max(0, mins.size() - cfg.getAbsorbWindowMinutes()); j < mins.size(); j++) {
                    RallyFlowSampler.Minute m = mins.get(j);
                    if (isLong && !Double.isInfinite(m.low)) extreme = Math.min(extreme, m.low);
                    if (!isLong && !Double.isInfinite(m.high)) extreme = Math.max(extreme, m.high);
                }
                return new EntrySignal(name, level, fc.absorptionNote(), fc.flipNote(), extreme, key);
            }
            if (lastNote == null) lastNote = String.format("%s %.2f: %s / %s", name, level, fc.absorptionNote(), fc.flipNote());
        }
        List<Gate> g = new ArrayList<>();
        g.add(new Gate("E1 Pullback level", false, lastNote == null ? "All levels cooling down after an attempt" : lastNote));
        entryStatus.put(side, new EntryStatus(symbol, side, g, Instant.now()));
        return null;
    }

    // ── Entry ───────────────────────────────────────────────────────

    /** Runs E4-E10 and places the order. Returns the open trade, or null if a gate rejected it. */
    public RallyTrade enter(String symbol, Side side, Assessment a, EntrySignal sig, int entryNo) {
        boolean isLong = side == Side.LONG;
        levelCooldown.put(sig.key(), System.currentTimeMillis()); // one attempt per level per 10 minutes
        List<Gate> g = new ArrayList<>();
        g.add(new Gate("E1 Pullback level", true, String.format("%s %.2f", sig.levelName(), sig.level())));
        g.add(new Gate("E2 Absorption", true, sig.absorptionNote()));
        g.add(new Gate("E3 Delta flip", true, sig.flipNote()));
        try {
            QuoteSnap q = data.liveQuote(symbol);
            if (q == null) return reject(side, symbol, g, "E4 No chasing", "No live quote");
            double atr = a.atr5();
            // Measured from the level that was just defended: on a strong trend day price
            // sits well above VWAP, and EMA20 / first-hour / order-block entries must be allowed.
            double chase = isLong ? q.ltp() - sig.level() : sig.level() - q.ltp();
            if (chase > cfg.getMaxChaseAtr() * atr) {
                return reject(side, symbol, g, "E4 No chasing", String.format("%.2f beyond the %s level (limit %.2f)",
                        chase, sig.levelName(), cfg.getMaxChaseAtr() * atr));
            }
            if (chase < 0) {
                return reject(side, symbol, g, "E4 No chasing", String.format("Price is back through the %s level", sig.levelName()));
            }
            g.add(new Gate("E4 No chasing", true, String.format("%.2f from the %s level", chase, sig.levelName())));

            Assessment now = selection.reassess(symbol, side);
            if (now == null || !now.allHardPass()) {
                return reject(side, symbol, g, "E5 Trend still valid", now == null ? "No data" : "Failed " + now.firstFailure());
            }
            g.add(new Gate("E5 Trend still valid", true, "All 12 hard gates pass"));

            double entry = isLong ? q.ltp() * 1.0005 : q.ltp() * 0.9995;
            double stop = isLong ? sig.pullbackExtreme() - cfg.getStopBufferAtr() * atr
                    : sig.pullbackExtreme() + cfg.getStopBufferAtr() * atr;
            double risk = isLong ? entry - stop : stop - entry;
            if (risk <= 0) return reject(side, symbol, g, "E6 Room", "Price already beyond the stop level");

            double obstacle = nearestObstacle(symbol, side, q);
            double room = Double.isInfinite(obstacle) ? Double.POSITIVE_INFINITY : Math.abs(obstacle - entry) / risk;
            if (room < cfg.getMinRoomR()) {
                return reject(side, symbol, g, "E6 Room", String.format("Only %.1fR to %.2f (need %.1fR)", room, obstacle, cfg.getMinRoomR()));
            }
            g.add(new Gate("E6 Room", true, Double.isInfinite(room) ? "Clear sky" : String.format("%.1fR to %.2f", room, obstacle)));

            String veto = bookVeto(symbol, isLong);
            if (veto != null) return reject(side, symbol, g, "E7 Order-book veto", veto);
            g.add(new Gate("E7 Order-book veto", true, "No persistent opposing supply"));

            double cap = capital.getCapital().doubleValue();
            int qty = (int) Math.min(cap * cfg.getRiskPct() / 100.0 / risk, cap / entry);
            if (qty <= 0) {
                return reject(side, symbol, g, "E8 Risk & size", String.format("Quantity 0 (risk %.2f/share, capital Rs.%.0f)", risk, cap));
            }
            g.add(new Gate("E8 Risk & size", true, String.format("Stop %.2f, risk %.2f/share, qty %d", stop, risk, qty)));

            BigDecimal need = marginRequired(symbol, isLong ? Constants.TRANSACTION_TYPE_BUY : Constants.TRANSACTION_TYPE_SELL, qty, entry);
            if (!margin.checkSufficientMargin(need, RallySelectionService.STRATEGY).sufficient()) {
                return reject(side, symbol, g, "E9 Margin", "Insufficient margin: need ~Rs." + need);
            }
            g.add(new Gate("E9 Margin", true, "Sufficient margin"));

            QuoteSnap fresh = data.liveQuote(symbol);
            double fp = fresh != null ? fresh.ltp() : q.ltp();
            if (isLong ? fp < entry - 0.3 * risk : fp > entry + 0.3 * risk) {
                return reject(side, symbol, g, "E10 Fresh price", String.format("Price reversed to %.2f", fp));
            }
            g.add(new Gate("E10 Fresh price", true, "Price has not reversed"));
            entryStatus.put(side, new EntryStatus(symbol, side, g, Instant.now()));

            log.info("[RALLY-TRADE] {} {} ALL ENTRY GATES PASSED - {} at {} {}", side, symbol, qty, sig.levelName(), sig.level());
            registry.checkAndWarnIfHeldElsewhere(symbol, RallySelectionService.STRATEGY);
            String orderId = placeMarket(symbol, isLong ? Constants.TRANSACTION_TYPE_BUY : Constants.TRANSACTION_TYPE_SELL, qty);
            Fill fill = poll(orderId);
            if (fill.rejected()) {
                selection.blacklist(symbol, "Broker rejected the order: " + fill.message());
                selection.releasePick(side);
                return reject(side, symbol, g, "Order", "Rejected by broker: " + fill.message());
            }
            if (!fill.filled()) {
                // Still pending after polling: cancel it, then adopt whatever really filled so a
                // filled position is never left unmanaged without a stop.
                fill = cancelAndResolve(orderId);
                if (!fill.filled()) {
                    selection.blacklist(symbol, "Entry order " + orderId + " not filled (" + fill.status() + ") - check Zerodha");
                    return reject(side, symbol, g, "Order", "Not filled (" + fill.status() + ") - cancelled, check Zerodha");
                }
                log.warn("[RALLY-TRADE] Entry order {} for {} resolved late: {} filled", orderId, symbol, fill.qty());
            }

            double realEntry = fill.avgPrice();
            double realRisk = isLong ? realEntry - stop : stop - realEntry;
            if (realRisk <= 0) realRisk = risk;
            RallyTrade t = new RallyTrade();
            t.symbol = symbol;
            t.side = side.name();
            t.entryNo = entryNo;
            t.levelName = sig.levelName();
            t.levelPrice = sig.level();
            t.score = now.score();
            t.entryPrice = realEntry;
            t.initialRisk = realRisk;
            t.initialStop = isLong ? realEntry - realRisk : realEntry + realRisk;
            t.stopLoss = t.initialStop;
            t.quantity = fill.qty();
            t.remainingQty = fill.qty();
            t.entryOrderId = orderId;
            repo.insert(t);
            registry.registerPosition(symbol, RallySelectionService.STRATEGY);
            log.info("[RALLY-TRADE] ENTRY CONFIRMED: {} {} qty={} entry={} stop={}", side, symbol, t.quantity, realEntry, t.stopLoss);
            return t;
        } catch (KiteException | Exception e) {
            log.warn("[RALLY-TRADE] Entry failed for {}: {}", symbol, e.getMessage());
            return reject(side, symbol, g, "Order", "Error: " + e.getMessage());
        }
    }

    private RallyTrade reject(Side side, String symbol, List<Gate> g, String gate, String reason) {
        g.add(new Gate(gate, false, reason));
        entryStatus.put(side, new EntryStatus(symbol, side, g, Instant.now()));
        log.info("[RALLY-TRADE] {} {} entry rejected at {}: {}", side, symbol, gate, reason);
        return null;
    }

    private double nearestObstacle(String symbol, Side side, QuoteSnap q) {
        boolean isLong = side == Side.LONG;
        var b = data.baseline(symbol);
        double best = isLong ? Double.POSITIVE_INFINITY : Double.NEGATIVE_INFINITY;
        List<Double> c = new ArrayList<>();
        if (b != null) { c.add(isLong ? b.high20() : b.low20()); c.add(isLong ? b.high52w() : b.low52w()); }
        double circuit = isLong ? q.upperCircuit() : q.lowerCircuit();
        if (circuit > 0) c.add(circuit);
        for (double x : c) {
            if (isLong && x > q.ltp() && x < best) best = x;
            if (!isLong && x < q.ltp() && x > best) best = x;
        }
        return best;
    }

    /** E7: veto only when the opposite side dominates persistently AND real trades agree. Null = no veto. */
    String bookVeto(String symbol, boolean isLong) {
        List<RallyFlowSampler.BookSample> samples = flow.bookSamples(symbol);
        if (samples.size() < 10) return null; // not enough evidence to veto
        int against = 0;
        for (var s : samples) {
            double opp = isLong ? s.askQty() : s.bidQty(), ours = isLong ? s.bidQty() : s.askQty();
            if (ours <= 0 ? opp > 0 : opp / ours >= cfg.getBookVetoRatio()) against++;
        }
        double share = (double) against / samples.size();
        if (share < cfg.getBookVetoPersistence()) return null;
        List<RallyFlowSampler.Minute> mins = flow.completedMinutes(symbol);
        long delta = 0;
        for (int i = Math.max(0, mins.size() - 5); i < mins.size(); i++) delta += mins.get(i).delta();
        boolean flowAgrees = isLong ? delta < 0 : delta > 0;
        return flowAgrees ? String.format("%s outweigh %s %.0f:1 in %.0f%% of samples and delta %+d agrees",
                isLong ? "Offers" : "Bids", isLong ? "bids" : "offers", cfg.getBookVetoRatio(), share * 100, delta) : null;
    }

    // ── Management ──────────────────────────────────────────────────

    /** Manages one open trade. Returns true if it is now fully closed. */
    public boolean manage(RallyTrade t) {
        try {
            QuoteSnap q = data.liveQuote(t.symbol);
            if (q == null) return false;
            boolean isLong = t.isLong();
            double ltp = q.ltp();
            if (isLong ? ltp <= t.stopLoss : ltp >= t.stopLoss) {
                String reason = !t.breakevenDone ? "SL_HIT" : !t.partialDone ? "BREAKEVEN_STOP" : "TRAIL_STOP";
                return exitAll(t, reason);
            }
            double r = (isLong ? ltp - t.entryPrice : t.entryPrice - ltp) / t.initialRisk;
            boolean changed = false;
            if (!t.breakevenDone && r >= cfg.getBreakevenAtR()) {
                t.stopLoss = isLong ? Math.max(t.stopLoss, t.entryPrice) : Math.min(t.stopLoss, t.entryPrice);
                t.breakevenDone = true;
                changed = true;
                log.info("[RALLY-TRADE] {} +{}R - stop to breakeven {}", t.symbol, cfg.getBreakevenAtR(), t.stopLoss);
            }
            if (!t.partialDone && r >= cfg.getPartialAtR()) {
                if (!bookPartial(t, ltp)) { if (changed) repo.updateManaged(t); return false; } // not filled - retry next tick
                changed = true;
            }
            if (t.partialDone) {
                double atr = RallyIndicators.atr(data.series(t.symbol), 14);
                List<Bar> fifteen = RallyIndicators.fifteenMinute(data.today(t.symbol));
                if (!fifteen.isEmpty() && atr > 0) {
                    Bar last = fifteen.get(fifteen.size() - 1);
                    double trail = isLong ? last.low() - cfg.getTrailBufferAtr() * atr : last.high() + cfg.getTrailBufferAtr() * atr;
                    boolean better = isLong ? trail > t.stopLoss && trail < ltp : trail < t.stopLoss && trail > ltp;
                    if (better) { t.stopLoss = trail; changed = true; }
                }
            }
            if (changed) repo.updateManaged(t);
            return false;
        } catch (KiteException | Exception e) {
            log.warn("[RALLY-TRADE] Manage failed for {} (retry next tick): {}", t.symbol, e.getMessage());
            return false;
        }
    }

    private boolean bookPartial(RallyTrade t, double ltp) throws KiteException, java.io.IOException, org.json.JSONException {
        boolean isLong = t.isLong();
        int qty = (int) Math.floor(t.quantity * cfg.getPartialPct() / 100.0);
        if (t.remainingQty >= 2) qty = Math.max(1, Math.min(qty, t.remainingQty - 1));
        else qty = 0;
        if (qty > 0) {
            String id = placeMarket(t.symbol, isLong ? Constants.TRANSACTION_TYPE_SELL : Constants.TRANSACTION_TYPE_BUY, qty);
            // From here on nothing may throw: the order exists, so state must be recorded.
            Fill f = poll(id);
            if (!f.filled() && !f.rejected()) f = cancelAndResolve(id);
            if (!f.filled()) { log.warn("[RALLY-TRADE] Partial for {} not filled ({}): {} - retry next tick", t.symbol, f.status(), f.message()); return false; }
            double px = f.avgPrice() > 0 ? f.avgPrice() : ltp;
            int done = Math.min(f.qty() > 0 ? f.qty() : qty, t.remainingQty);
            t.realizedPnl += (isLong ? px - t.entryPrice : t.entryPrice - px) * done;
            t.remainingQty -= done;
            log.info("[RALLY-TRADE] PARTIAL {}: booked {} @ {}", t.symbol, done, px);
        }
        t.partialDone = true;
        t.stopLoss = isLong ? Math.max(t.stopLoss, t.entryPrice) : Math.min(t.stopLoss, t.entryPrice);
        t.breakevenDone = true;
        return true;
    }

    /** Exits the remaining quantity. False only if the broker rejected it (retried next tick). */
    public boolean exitAll(RallyTrade t, String reason) {
        boolean isLong = t.isLong();
        try {
            if (t.remainingQty > 0) {
                // Never sell what is no longer held (manual close in Kite, broker square-off, or an
                // earlier exit order that timed out but went through) - that would open a reverse position.
                Integer held = heldQuantity(t.symbol, isLong);
                if (held != null && held <= 0) {
                    log.warn("[RALLY-TRADE] {} has no open MIS position at the broker - closing in records only ({})", t.symbol, reason);
                    double px = lastPrice(t);
                    t.realizedPnl += (isLong ? px - t.entryPrice : t.entryPrice - px) * t.remainingQty;
                    t.exitPrice = px;
                    reason = reason + "_POSITION_ALREADY_CLOSED";
                } else {
                    int qty = held == null ? t.remainingQty : Math.min(t.remainingQty, held);
                    String id = placeMarket(t.symbol, isLong ? Constants.TRANSACTION_TYPE_SELL : Constants.TRANSACTION_TYPE_BUY, qty);
                    // From here on nothing may throw: the order exists, so state must be recorded.
                    Fill f = poll(id);
                    if (!f.filled() && !f.rejected()) f = cancelAndResolve(id);
                    if (!f.filled()) {
                        log.error("[RALLY-TRADE] Exit of {} not filled ({} {}): {} - retry next tick", t.symbol, reason, f.status(), f.message());
                        return false;
                    }
                    double px = f.avgPrice() > 0 ? f.avgPrice() : lastPrice(t);
                    int done = Math.min(f.qty() > 0 ? f.qty() : qty, t.remainingQty);
                    t.realizedPnl += (isLong ? px - t.entryPrice : t.entryPrice - px) * done;
                    t.remainingQty -= done;
                    t.exitPrice = px;
                    if (t.remainingQty > 0 && (held == null || held > done)) {
                        repo.updateManaged(t);
                        log.warn("[RALLY-TRADE] Exit of {} only partly filled ({} of {}) - rest retried next tick", t.symbol, done, qty);
                        return false;
                    }
                }
            }
            t.exitReason = reason;
            t.status = "CLOSED";
            t.remainingQty = 0;
            repo.close(t);
            registry.releasePosition(t.symbol, RallySelectionService.STRATEGY);
            log.info("[RALLY-TRADE] EXIT {} {} reason={} P&L={} ({}R)", t.side, t.symbol, reason,
                    Math.round(t.realizedPnl * 100) / 100.0, Math.round(t.rMultiple() * 100) / 100.0);
            return true;
        } catch (KiteException | Exception e) {
            log.error("[RALLY-TRADE] Exit of {} failed ({}): {} - retry next tick", t.symbol, reason, e.getMessage());
            return false;
        }
    }

    // ── Broker helpers ──────────────────────────────────────────────

    record Fill(boolean filled, boolean rejected, String status, String message, double avgPrice, int qty) {}

    private Fill poll(String orderId) {
        String last = "UNKNOWN";
        for (int i = 1; i <= cfg.getOrderPollMaxAttempts(); i++) {
            try {
                List<Order> h = kite.getOrderHistory(orderId);
                if (h != null && !h.isEmpty()) {
                    Order o = h.get(h.size() - 1);
                    last = o.status;
                    if ("COMPLETE".equals(o.status)) return new Fill(true, false, last, "", num(o.averagePrice), (int) num(o.filledQuantity));
                    if ("REJECTED".equals(o.status) || "CANCELLED".equals(o.status)) {
                        int filledQty = (int) num(o.filledQuantity);
                        if (filledQty > 0) return new Fill(true, false, last, "partly filled", num(o.averagePrice), filledQty);
                        return new Fill(false, true, last, o.statusMessage == null ? last : o.statusMessage, 0, 0);
                    }
                }
            } catch (KiteException | Exception e) {
                log.warn("[RALLY-TRADE] Poll {} for {} failed: {}", i, orderId, e.getMessage());
            }
            try { Thread.sleep(cfg.getOrderPollIntervalMs()); } catch (InterruptedException ie) { Thread.currentThread().interrupt(); break; }
        }
        return new Fill(false, false, last, "", 0, 0);
    }

    /** Cancels a still-pending order, then reads its final state once. */
    private Fill cancelAndResolve(String orderId) {
        try { kite.cancelOrder(orderId, Constants.VARIETY_REGULAR); }
        catch (KiteException | Exception e) { log.warn("[RALLY-TRADE] Cancel of {} failed (may already be complete): {}", orderId, e.getMessage()); }
        try {
            List<Order> h = kite.getOrderHistory(orderId);
            if (h != null && !h.isEmpty()) {
                Order o = h.get(h.size() - 1);
                int q = (int) num(o.filledQuantity);
                if (q > 0) return new Fill(true, false, o.status, "", num(o.averagePrice), q);
                return new Fill(false, !"OPEN".equals(o.status), o.status, o.statusMessage == null ? "" : o.statusMessage, 0, 0);
            }
        } catch (KiteException | Exception e) {
            log.warn("[RALLY-TRADE] Final state of {} unknown: {}", orderId, e.getMessage());
        }
        return new Fill(false, false, "UNKNOWN", "", 0, 0);
    }

    /** Net MIS quantity held at the broker in the trade's direction; null if it cannot be read. */
    Integer heldQuantity(String symbol, boolean isLong) {
        try {
            Map<String, List<com.zerodhatech.models.Position>> pos = kite.getPositions();
            if (pos == null || pos.get("net") == null) return null;
            int net = 0;
            for (var p : pos.get("net")) {
                if (symbol.equals(p.tradingSymbol) && Constants.EXCHANGE_NSE.equals(p.exchange) && Constants.PRODUCT_MIS.equals(p.product)) {
                    net += p.netQuantity;
                }
            }
            return isLong ? net : -net;
        } catch (KiteException | Exception e) {
            log.warn("[RALLY-TRADE] Positions unavailable for {} - exiting the recorded quantity: {}", symbol, e.getMessage());
            return null;
        }
    }

    private double lastPrice(RallyTrade t) {
        QuoteSnap q = data.quote(t.symbol);
        return q != null && q.ltp() > 0 ? q.ltp() : t.stopLoss;
    }

    private static double num(String s) {
        try { return s == null ? 0 : Double.parseDouble(s); } catch (Exception e) { return 0; }
    }

    private BigDecimal marginRequired(String symbol, String tx, int qty, double price) {
        try {
            MarginCalculationParams p = new MarginCalculationParams();
            p.tradingSymbol = symbol; p.exchange = Constants.EXCHANGE_NSE; p.transactionType = tx;
            p.variety = Constants.VARIETY_REGULAR; p.product = Constants.PRODUCT_MIS;
            p.orderType = Constants.ORDER_TYPE_MARKET; p.quantity = qty; p.price = 0; p.triggerPrice = 0;
            List<MarginCalculationData> r = kite.getMarginCalculation(List.of(p));
            if (r != null && !r.isEmpty() && r.get(0).total > 0) return BigDecimal.valueOf(r.get(0).total);
        } catch (KiteException | Exception e) {
            log.warn("[RALLY-TRADE] Margin calc failed for {} - using notional: {}", symbol, e.getMessage());
        }
        return BigDecimal.valueOf(price * qty);
    }

    private String placeMarket(String symbol, String tx, int qty) throws KiteException, java.io.IOException, org.json.JSONException {
        OrderParams p = new OrderParams();
        p.tradingsymbol = symbol; p.exchange = Constants.EXCHANGE_NSE; p.transactionType = tx; p.quantity = qty;
        p.orderType = Constants.ORDER_TYPE_MARKET; p.product = Constants.PRODUCT_MIS;
        p.validity = Constants.VALIDITY_DAY; p.marketProtection = -1;
        Order o = kite.placeOrder(p, Constants.VARIETY_REGULAR);
        return o.orderId;
    }
}