package com.trading.swing.retest.service;

import com.trading.momentumstockofday.domain.MomentumCandidate;
import com.trading.shared.risk.AccountMarginGuard;
import com.trading.shared.risk.CrossStrategyPositionRegistry;
import com.trading.swing.retest.config.SwingRetestConfig;
import com.trading.swing.retest.domain.SwingRetestTrade;
import com.trading.swing.retest.repository.SwingRetestTradeRepository;
import com.zerodhatech.kiteconnect.KiteConnect;
import com.zerodhatech.kiteconnect.kitehttp.exceptions.KiteException;
import com.zerodhatech.kiteconnect.utils.Constants;
import com.zerodhatech.models.Order;
import com.zerodhatech.models.OrderParams;
import com.zerodhatech.models.Quote;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.util.List;
import java.util.Map;

/**
 * SwingRetestTradingService — entry gates, intraday (MIS) orders and
 * trade management for the daily-level retest strategy.
 *
 * ENTRY GATES (hard AND, no scoring, each recorded for the dashboard):
 *  1. LEVEL_RETEST      - a counted retest of a flipped daily level with a
 *                         rejection candle (SwingRetestSignalService).
 *  2. VWAP_SIDE         - LONG above VWAP, SHORT below.
 *  3. STRUCTURAL_RISK   - stop beyond the level (stopAtr x ATR) or beyond
 *                         the retest wick, whichever is further; risk > 0.
 *  4. ROOM_TO_TARGET    - next daily level >= minRoomR x risk away (it
 *                         becomes the target); no level beyond -> target
 *                         is defaultTargetR x risk.
 *  5. POSITION_SIZING   - 1% of capital / risk-per-share, capped by capital.
 *  6. MARGIN_CHECK      - Zerodha's real margin API.
 *  7. FRESH_PRICE_CHECK - re-fetched LTP has not reversed >= 30% of risk.
 *
 * MANAGEMENT (every scheduler tick): stop / target checks on live LTP;
 * at partialAtR x R book half and move the stop to breakeven; after that
 * trail the stop trailAtr x 5-min ATR behind price; force exit at 15:15.
 */
@Service
@Slf4j
public class SwingRetestTradingService {

    private static final String STRATEGY = "SWING_RETEST";

    private final KiteConnect kiteConnect;
    private final SwingRetestConfig config;
    private final SwingRetestTradeRepository repository;
    private final AccountMarginGuard marginGuard;
    private final CrossStrategyPositionRegistry positionRegistry;
    private final SwingRetestSignalService signalService;
    private final SwingRetestGateStatusService gateStatus;
    private final com.trading.swing.retest.repository.SwingRetestCapitalRepository capitalRepository; // UI-settable

    public SwingRetestTradingService(KiteConnect kiteConnect, SwingRetestConfig config,
                                     SwingRetestTradeRepository repository, AccountMarginGuard marginGuard,
                                     CrossStrategyPositionRegistry positionRegistry,
                                     SwingRetestSignalService signalService,
                                     SwingRetestGateStatusService gateStatus,
                                     com.trading.swing.retest.repository.SwingRetestCapitalRepository capitalRepository) {
        this.kiteConnect = kiteConnect;
        this.config = config;
        this.repository = repository;
        this.marginGuard = marginGuard;
        this.positionRegistry = positionRegistry;
        this.signalService = signalService;
        this.gateStatus = gateStatus;
        this.capitalRepository = capitalRepository;
    }

    // ── Entry ─────────────────────────────────────────────────────────

    public SwingRetestTrade enter(MomentumCandidate candidate, SwingRetestSignalService.RetestSignal sig) {
        String symbol = candidate.getSymbol();
        boolean isLong = "LONG".equals(sig.direction());
        try {
            gateStatus.initGatesPending(symbol);

            // GATE 1: Level retest
            if (!sig.triggered()) {
                gateStatus.record(symbol, "LEVEL_RETEST", false, sig.note());
                throw new SwingRetestException(symbol + " - LEVEL_RETEST FAILED: " + sig.note());
            }
            gateStatus.record(symbol, "LEVEL_RETEST", true, sig.note());

            double ltp = fetchLtp(symbol);
            if (ltp <= 0) throw new SwingRetestException("Could not fetch a valid live price for " + symbol);
            double entry = isLong ? ltp * 1.0005 : ltp * 0.9995; // slippage allowance, same as other strategies

            // GATE 2: VWAP side
            boolean vwapOk = isLong ? entry > sig.vwap() : entry < sig.vwap();
            if (!vwapOk) {
                String why = String.format("Price %.2f is %s VWAP %.2f", entry, isLong ? "below" : "above", sig.vwap());
                gateStatus.record(symbol, "VWAP_SIDE", false, why);
                throw new SwingRetestException(symbol + " - VWAP_SIDE FAILED: " + why);
            }
            gateStatus.record(symbol, "VWAP_SIDE", true, String.format("VWAP %.2f", sig.vwap()));

            // GATE 3: Structural risk
            double buf = sig.atr5m() * config.getStopAtr();
            double stop = isLong
                    ? Math.min(sig.levelPrice() - buf, sig.trigger().low() - sig.atr5m() * 0.05)
                    : Math.max(sig.levelPrice() + buf, sig.trigger().high() + sig.atr5m() * 0.05);
            double risk = isLong ? entry - stop : stop - entry;
            if (risk <= 0) {
                gateStatus.record(symbol, "STRUCTURAL_RISK", false, "Price already beyond the stop level");
                throw new SwingRetestException(symbol + " - STRUCTURAL_RISK FAILED: risk non-positive");
            }
            gateStatus.record(symbol, "STRUCTURAL_RISK", true, String.format("Stop %.2f, risk %.2f/share", stop, risk));

            // GATE 4: Room to the next daily level
            double target;
            if (Double.isNaN(sig.nextLevelPrice())) {
                target = isLong ? entry + risk * config.getDefaultTargetR() : entry - risk * config.getDefaultTargetR();
                gateStatus.record(symbol, "ROOM_TO_TARGET", true, String.format(
                        "No daily level beyond - target %.2f (%.1fR)", target, config.getDefaultTargetR()));
            } else {
                double room = (isLong ? sig.nextLevelPrice() - entry : entry - sig.nextLevelPrice()) / risk;
                if (room < config.getMinRoomR()) {
                    String why = String.format("Next level %.2f only %.2fR away (need %.1fR)",
                            sig.nextLevelPrice(), room, config.getMinRoomR());
                    gateStatus.record(symbol, "ROOM_TO_TARGET", false, why);
                    throw new SwingRetestException(symbol + " - ROOM_TO_TARGET FAILED: " + why);
                }
                target = sig.nextLevelPrice();
                gateStatus.record(symbol, "ROOM_TO_TARGET", true, String.format("Target = next level %.2f (%.2fR)", target, room));
            }

            // GATE 5: Position sizing
            double capital = capitalRepository.getCapital().doubleValue(); // set from the dashboard
            int qty = Math.min((int) (capital * 0.01 / risk), (int) (capital / entry));
            if (qty <= 0) {
                gateStatus.record(symbol, "POSITION_SIZING", false, "Computed quantity is 0");
                throw new SwingRetestException(symbol + " - POSITION_SIZING FAILED: quantity 0");
            }
            gateStatus.record(symbol, "POSITION_SIZING", true, "Quantity=" + qty);

            // GATE 6: Margin
            BigDecimal need = realMarginRequired(symbol, isLong ? Constants.TRANSACTION_TYPE_BUY : Constants.TRANSACTION_TYPE_SELL, qty, entry);
            if (!marginGuard.checkSufficientMargin(need, STRATEGY).sufficient()) {
                gateStatus.record(symbol, "MARGIN_CHECK", false, "Insufficient margin: need ~Rs." + need);
                throw new SwingRetestException(symbol + " - MARGIN_CHECK FAILED");
            }
            gateStatus.record(symbol, "MARGIN_CHECK", true, "Sufficient margin confirmed");
            positionRegistry.checkAndWarnIfHeldElsewhere(symbol, STRATEGY);

            // GATE 7: Fresh price
            double fresh = fetchLtp(symbol);
            if (isLong ? fresh < entry - risk * 0.3 : fresh > entry + risk * 0.3) {
                gateStatus.record(symbol, "FRESH_PRICE_CHECK", false, String.format(
                        "Price moved %.2f of %.2f risk against the trade", Math.abs(fresh - entry), risk));
                throw new SwingRetestException(symbol + " - FRESH_PRICE_CHECK FAILED");
            }
            gateStatus.record(symbol, "FRESH_PRICE_CHECK", true, "Price has not reversed");

            log.info("[SWING-RETEST] {} ALL 7 GATES PASSED - {} at retest #{} of {} {}",
                    symbol, sig.direction(), sig.retestNo(), sig.levelName(), sig.levelPrice());

            String orderId = placeMarketOrder(symbol, isLong ? Constants.TRANSACTION_TYPE_BUY : Constants.TRANSACTION_TYPE_SELL, qty);
            Fill fill = pollForFill(orderId);
            if (!fill.filled()) {
                throw new SwingRetestException(symbol + " - entry order not confirmed filled (" + fill.status() + "), orderId=" + orderId);
            }

            // Re-anchor on the real fill: same stop level; target keeps its R distance if it was R-based.
            double realEntry = fill.avgPrice();
            double realRisk = isLong ? realEntry - stop : stop - realEntry;
            if (realRisk <= 0) realRisk = risk;
            double realStop = isLong ? realEntry - realRisk : realEntry + realRisk;
            double realTarget = Double.isNaN(sig.nextLevelPrice())
                    ? (isLong ? realEntry + realRisk * config.getDefaultTargetR() : realEntry - realRisk * config.getDefaultTargetR())
                    : target;

            positionRegistry.registerPosition(symbol, STRATEGY);
            SwingRetestTrade saved = repository.save(SwingRetestTrade.builder()
                    .symbol(symbol).sector(candidate.getSector()).sectorRank(candidate.getSectorRank())
                    .direction(sig.direction()).levelName(sig.levelName()).levelPrice(bd(sig.levelPrice()))
                    .retestNo(sig.retestNo()).entryPrice(bd(realEntry)).initialStop(bd(realStop))
                    .stopLoss(bd(realStop)).target(bd(realTarget))
                    .quantity(fill.filledQty()).remainingQty(fill.filledQty())
                    .entryOrderId(orderId).build());
            log.info("[SWING-RETEST] ENTRY CONFIRMED: {} {} qty={} entry={} stop={} target={}",
                    sig.direction(), symbol, fill.filledQty(), realEntry, realStop, realTarget);
            return saved;

        } catch (SwingRetestException e) {
            throw e;
        } catch (KiteException | Exception e) {
            throw new SwingRetestException("Order placement failed for " + symbol, e);
        }
    }

    // ── Management ────────────────────────────────────────────────────

    /** @return the refreshed trade if still open, or null once fully closed. */
    public SwingRetestTrade monitor(SwingRetestTrade t) {
        try {
            double ltp = fetchLtp(t.getSymbol());
            if (ltp <= 0) return t;
            boolean isLong = "LONG".equals(t.getDirection());
            double entry = t.getEntryPrice().doubleValue();
            double stop = t.getStopLoss().doubleValue();
            double target = t.getTarget().doubleValue();
            double r0 = Math.abs(entry - t.getInitialStop().doubleValue());

            if (isLong ? ltp <= stop : ltp >= stop) {
                String reason = !t.isPartialDone() ? "SL_HIT"
                        : Math.abs(stop - entry) < 0.01 ? "BREAKEVEN_STOP" : "TRAIL_STOP";
                return exitRemaining(t, reason) ? null : t;
            }
            if (isLong ? ltp >= target : ltp <= target) {
                return exitRemaining(t, "TARGET_HIT") ? null : t;
            }

            if (!t.isPartialDone() && r0 > 0
                    && (isLong ? ltp >= entry + r0 * config.getPartialAtR() : ltp <= entry - r0 * config.getPartialAtR())) {
                return bookPartial(t, entry);
            }

            if (t.isPartialDone()) {
                double atr5 = signalService.currentAtr5m(t.getSymbol());
                if (atr5 > 0) {
                    double trail = isLong ? ltp - atr5 * config.getTrailAtr() : ltp + atr5 * config.getTrailAtr();
                    if (isLong ? trail > stop : trail < stop) {
                        repository.updateStop(t.getTradeId(), bd(trail));
                        return t.toBuilder().stopLoss(bd(trail)).build();
                    }
                }
            }
            return t;
        } catch (KiteException | Exception e) {
            log.warn("[SWING-RETEST] Monitor failed for {} (retry next tick): {}", t.getSymbol(), e.getMessage());
            return t;
        }
    }

    private SwingRetestTrade bookPartial(SwingRetestTrade t, double entry) throws KiteException, java.io.IOException, org.json.JSONException {
        boolean isLong = "LONG".equals(t.getDirection());
        int half = t.getRemainingQty() / 2;
        BigDecimal pnl = t.getRealizedPnl() == null ? BigDecimal.ZERO : t.getRealizedPnl();
        int remaining = t.getRemainingQty();
        if (half > 0) {
            String orderId = placeMarketOrder(t.getSymbol(),
                    isLong ? Constants.TRANSACTION_TYPE_SELL : Constants.TRANSACTION_TYPE_BUY, half);
            Fill fill = pollForFill(orderId);
            if (fill.rejected()) {
                log.warn("[SWING-RETEST] Partial exit for {} {} - will retry next tick", t.getSymbol(), fill.status());
                return t;
            }
            double px = fill.filled() ? fill.avgPrice() : fetchLtp(t.getSymbol());
            pnl = pnl.add(bd((isLong ? px - entry : entry - px) * half));
            remaining -= half;
            log.info("[SWING-RETEST] PARTIAL: {} booked {} @ {} - stop to breakeven {}", t.getSymbol(), half, px, entry);
        } else {
            log.info("[SWING-RETEST] {} reached 1R with qty 1 - stop moved to breakeven {}", t.getSymbol(), entry);
        }
        repository.markPartial(t.getTradeId(), remaining, bd(entry), pnl);
        return t.toBuilder().partialDone(true).remainingQty(remaining).stopLoss(bd(entry)).realizedPnl(pnl).build();
    }

    /** Exits the remaining quantity. Returns false only if the broker rejected the order (retried next tick). */
    public boolean exitRemaining(SwingRetestTrade t, String reason) {
        boolean isLong = "LONG".equals(t.getDirection());
        try {
            String orderId = placeMarketOrder(t.getSymbol(),
                    isLong ? Constants.TRANSACTION_TYPE_SELL : Constants.TRANSACTION_TYPE_BUY, t.getRemainingQty());
            Fill fill = pollForFill(orderId);
            if (fill.rejected()) {
                log.error("[SWING-RETEST] Exit order for {} {} ({}) - will retry next tick", t.getSymbol(), fill.status(), reason);
                return false;
            }
            double px = fill.filled() ? fill.avgPrice() : fetchLtp(t.getSymbol());
            if (!fill.filled()) {
                log.warn("[SWING-RETEST] Exit order {} for {} not confirmed filled yet ({}) - recording at LTP {}",
                        orderId, t.getSymbol(), fill.status(), px);
            }
            double entry = t.getEntryPrice().doubleValue();
            BigDecimal pnl = (t.getRealizedPnl() == null ? BigDecimal.ZERO : t.getRealizedPnl())
                    .add(bd((isLong ? px - entry : entry - px) * t.getRemainingQty()));
            repository.markClosed(t.getTradeId(), bd(px), reason, pnl);
            positionRegistry.releasePosition(t.getSymbol(), STRATEGY);
            log.info("[SWING-RETEST] EXIT: {} qty={} @ {} reason={} total P&L={}", t.getSymbol(), t.getRemainingQty(), px, reason, pnl);
            return true;
        } catch (KiteException | Exception e) {
            log.error("[SWING-RETEST] Exit FAILED for {} ({}): {} - will retry next tick", t.getSymbol(), reason, e.getMessage());
            return false;
        }
    }

    // ── Broker helpers ────────────────────────────────────────────────

    private record Fill(boolean filled, boolean rejected, String status, double avgPrice, int filledQty) {}

    private Fill pollForFill(String orderId) {
        String last = "UNKNOWN";
        for (int attempt = 1; attempt <= config.getOrderPollMaxAttempts(); attempt++) {
            try {
                List<Order> history = kiteConnect.getOrderHistory(orderId);
                if (history != null && !history.isEmpty()) {
                    Order o = history.get(history.size() - 1);
                    last = o.status;
                    if ("COMPLETE".equals(o.status)) return new Fill(true, false, last, parseD(o.averagePrice), parseI(o.filledQuantity));
                    if ("REJECTED".equals(o.status) || "CANCELLED".equals(o.status)) return new Fill(false, true, last, 0, 0);
                }
            } catch (KiteException | Exception e) {
                log.warn("[SWING-RETEST] Poll {} for order {} failed: {}", attempt, orderId, e.getMessage());
            }
            try { Thread.sleep(config.getOrderPollIntervalMs()); }
            catch (InterruptedException ie) { Thread.currentThread().interrupt(); break; }
        }
        return new Fill(false, false, last, 0, 0);
    }

    private double parseD(String s) { try { return s != null ? Double.parseDouble(s) : 0; } catch (Exception e) { return 0; } }
    private int parseI(String s) { try { return s != null ? Integer.parseInt(s) : 0; } catch (Exception e) { return 0; } }
    private BigDecimal bd(double v) { return BigDecimal.valueOf(v).setScale(2, RoundingMode.HALF_UP); }

    private BigDecimal realMarginRequired(String symbol, String txType, int qty, double price) {
        try {
            var p = new com.zerodhatech.models.MarginCalculationParams();
            p.tradingSymbol = symbol; p.exchange = Constants.EXCHANGE_NSE; p.transactionType = txType;
            p.variety = Constants.VARIETY_REGULAR; p.product = Constants.PRODUCT_MIS;
            p.orderType = Constants.ORDER_TYPE_MARKET; p.quantity = qty; p.price = 0; p.triggerPrice = 0;
            var res = kiteConnect.getMarginCalculation(List.of(p));
            if (res != null && !res.isEmpty() && res.get(0).total > 0) return BigDecimal.valueOf(res.get(0).total);
        } catch (KiteException | Exception e) {
            log.warn("[SWING-RETEST] Margin calc failed for {}, using notional: {}", symbol, e.getMessage());
        }
        return BigDecimal.valueOf(price).multiply(BigDecimal.valueOf(qty));
    }

    private double fetchLtp(String symbol) throws KiteException, java.io.IOException, org.json.JSONException {
        Map<String, Quote> q = kiteConnect.getQuote(new String[]{"NSE:" + symbol});
        Quote quote = q.get("NSE:" + symbol);
        return quote != null ? quote.lastPrice : 0.0;
    }

    private String placeMarketOrder(String symbol, String txType, int qty)
            throws KiteException, java.io.IOException, org.json.JSONException {
        OrderParams p = new OrderParams();
        p.tradingsymbol = symbol; p.exchange = "NSE"; p.transactionType = txType; p.quantity = qty;
        p.orderType = Constants.ORDER_TYPE_MARKET; p.product = Constants.PRODUCT_MIS;
        p.validity = Constants.VALIDITY_DAY; p.marketProtection = -1;
        Order order = kiteConnect.placeOrder(p, Constants.VARIETY_REGULAR);
        return order.orderId;
    }
}