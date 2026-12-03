package com.trading.dualentry.service;

import com.trading.dualentry.config.DualEntryConfig;
import com.trading.dualentry.domain.DualEntryTrade;
import com.trading.dualentry.exception.DualEntryStrategyException;
import com.trading.dualentry.repository.DualEntryTradeRepository;
import com.trading.momentumstockofday.domain.MomentumCandidate;
import com.trading.shared.risk.AccountMarginGuard;
import com.trading.shared.risk.CrossStrategyPositionRegistry;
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
 * DualEntryTradingService — order placement for the isolated Dual Entry
 * strategy, rewritten per explicit user request to ORDER BLOCK + VOLUME
 * PROFILE only, keeping the essential safety checks.
 *
 * GATES (hard AND, no scoring, each recorded for the dashboard):
 *  1. ORDER_BLOCK       - fresh OB retest with a rejection candle
 *                         (detected in DualEntryCandleService), and the
 *                         swing target is at least minRewardRisk x R away
 *                         from the live entry price.
 *  2. VOLUME_PROFILE    - the OB zone contains the session POC, or the
 *                         VAL (LONG) / VAH (SHORT), within tolerance.
 *  3. STRUCTURAL_RISK   - stop beyond the OB zone gives a positive risk.
 *  4. POSITION_SIZING   - 1% of capital / risk-per-share, capped by
 *                         affordability, qty > 0.
 *  5. MARGIN_CHECK      - Zerodha's real margin API confirms enough margin.
 *  6. FRESH_PRICE_CHECK - re-fetched LTP has not reversed >= 30% of R.
 *
 * Removed per request: price-breakout, skip-rule, noise-floor, trend,
 * daily/30-min S/R, order book, market profile and order flow gates.
 * Isolation: own exception, domain, repository, scheduler and config;
 * no dependency on MomentumCandleService or MomentumTradingService.
 */
@Service
@Slf4j
public class DualEntryTradingService {

    private final KiteConnect kiteConnect;
    private final DualEntryConfig config;
    private final DualEntryTradeRepository repository;
    private final AccountMarginGuard marginGuard;
    private final CrossStrategyPositionRegistry positionRegistry;
    private final com.trading.institutional.service.VolumeProfileConfirmationService volumeProfileService;
    private final DualEntryGateStatusService gateStatusService;
    private final com.trading.dualentry.repository.DualEntryCapitalRepository capitalRepository; // UI-settable capital

    public DualEntryTradingService(KiteConnect kiteConnect, DualEntryConfig config,
                                   DualEntryTradeRepository repository, AccountMarginGuard marginGuard,
                                   CrossStrategyPositionRegistry positionRegistry,
                                   com.trading.institutional.service.VolumeProfileConfirmationService volumeProfileService,
                                   DualEntryGateStatusService gateStatusService,
                                   com.trading.dualentry.repository.DualEntryCapitalRepository capitalRepository) {
        this.kiteConnect = kiteConnect;
        this.config = config;
        this.repository = repository;
        this.marginGuard = marginGuard;
        this.positionRegistry = positionRegistry;
        this.volumeProfileService = volumeProfileService;
        this.gateStatusService = gateStatusService;
        this.capitalRepository = capitalRepository;
    }

    private record FillResult(boolean filled, double avgPrice, int filledQty) {}

    private FillResult pollForFill(String orderId) {
        for (int attempt = 1; attempt <= config.getOrderPollMaxAttempts(); attempt++) {
            try {
                List<Order> history = kiteConnect.getOrderHistory(orderId);
                if (history != null && !history.isEmpty()) {
                    Order latest = history.get(history.size() - 1);
                    if ("COMPLETE".equals(latest.status)) {
                        return new FillResult(true, safeParseDouble(latest.averagePrice),
                                safeParseInt(latest.filledQuantity));
                    }
                    if ("REJECTED".equals(latest.status) || "CANCELLED".equals(latest.status)) {
                        return new FillResult(false, 0, 0);
                    }
                }
            } catch (KiteException | Exception e) {
                log.warn("[DUAL-ENTRY-TRADE] Poll attempt {} for order {} failed: {}", attempt, orderId, e.getMessage());
            }
            try { Thread.sleep(config.getOrderPollIntervalMs()); }
            catch (InterruptedException ie) { Thread.currentThread().interrupt(); break; }
        }
        return new FillResult(false, 0, 0);
    }

    private double safeParseDouble(String s) { try { return s != null ? Double.parseDouble(s) : 0.0; } catch (Exception e) { return 0.0; } }
    private int safeParseInt(String s) { try { return s != null ? Integer.parseInt(s) : 0; } catch (Exception e) { return 0; } }

    private static final String ENTRY_MODE = "OB_RETEST"; // fits the entry_mode VARCHAR(10) column

    public DualEntryTrade enterOrderBlock(MomentumCandidate candidate,
                                          DualEntryCandleService.OrderBlockSignal signal) {
        String symbol = candidate.getSymbol();
        String direction = signal.direction();
        boolean isLong = "LONG".equals(direction);

        try {
            gateStatusService.initGatesPending(symbol);

            double ltp = fetchLtp(symbol);
            if (ltp <= 0) throw new DualEntryStrategyException("Could not fetch valid live price for " + symbol);
            double entry = isLong ? ltp * 1.0005 : ltp * 0.9995; // same slippage allowance as before

            double zoneHigh = signal.zoneHigh(), zoneLow = signal.zoneLow();
            double stop = isLong ? zoneLow - signal.atr() * config.getObStopAtrBuffer()
                    : zoneHigh + signal.atr() * config.getObStopAtrBuffer();
            double riskPerShare = isLong ? entry - stop : stop - entry;

            // ── GATE 1: Order Block (signal + room to swing target) ──
            double reward = isLong ? signal.swingTarget() - entry : entry - signal.swingTarget();
            double rr = riskPerShare > 0 ? reward / riskPerShare : 0;
            if (!signal.triggered() || rr < config.getMinRewardRisk()) {
                String why = !signal.triggered() ? signal.note()
                        : String.format("Swing target %.2f only %.2fR away (need %.1fR)",
                        signal.swingTarget(), rr, config.getMinRewardRisk());
                gateStatusService.record(symbol, "ORDER_BLOCK", false, why);
                throw new DualEntryStrategyException(symbol + " - ORDER_BLOCK FAILED: " + why);
            }
            gateStatusService.record(symbol, "ORDER_BLOCK", true,
                    String.format("%s; target %.2f = %.2fR", signal.note(), signal.swingTarget(), rr));

            // ── GATE 2: Volume Profile (zone overlaps POC or VAL/VAH) ──
            var vp = volumeProfileService.computeProfile(symbol);
            if (vp == null) {
                gateStatusService.record(symbol, "VOLUME_PROFILE", false, "No volume profile data yet");
                throw new DualEntryStrategyException(symbol + " - VOLUME_PROFILE FAILED: no profile data");
            }
            double tol = vp.bucketSize() * config.getVpZoneToleranceBuckets();
            double edge = isLong ? vp.val() : vp.vah();
            boolean pocInZone = vp.poc() >= zoneLow - tol && vp.poc() <= zoneHigh + tol;
            boolean edgeInZone = edge >= zoneLow - tol && edge <= zoneHigh + tol;
            if (!pocInZone && !edgeInZone) {
                String why = String.format("Zone %.2f-%.2f has no POC (%.2f) or %s (%.2f) - low-volume area",
                        zoneLow, zoneHigh, vp.poc(), isLong ? "VAL" : "VAH", edge);
                gateStatusService.record(symbol, "VOLUME_PROFILE", false, why);
                throw new DualEntryStrategyException(symbol + " - VOLUME_PROFILE FAILED: " + why);
            }
            gateStatusService.record(symbol, "VOLUME_PROFILE", true, pocInZone
                    ? String.format("POC %.2f inside zone", vp.poc())
                    : String.format("%s %.2f inside zone", isLong ? "VAL" : "VAH", edge));

            // ── GATE 3: Structural Risk ──
            if (riskPerShare <= 0) {
                gateStatusService.record(symbol, "STRUCTURAL_RISK", false, "Price already beyond the stop level");
                throw new DualEntryStrategyException(symbol + " - STRUCTURAL_RISK FAILED: risk non-positive");
            }
            gateStatusService.record(symbol, "STRUCTURAL_RISK", true,
                    String.format("Stop %.2f, risk %.2f/share", stop, riskPerShare));

            // ── GATE 4: Position Sizing (1% risk, capped by affordability) ──
            double capital = capitalRepository.getCapital().doubleValue(); // set from the dashboard
            double riskAmt = capital * 0.01;
            int riskBasedQty = (int) (riskAmt / riskPerShare);
            int affordableQty = (int) (capital / entry);
            int qty = Math.min(riskBasedQty, affordableQty);
            if (qty <= 0) {
                gateStatusService.record(symbol, "POSITION_SIZING", false, "Computed quantity is 0");
                throw new DualEntryStrategyException(symbol + " - POSITION_SIZING FAILED: computed quantity is 0");
            }
            gateStatusService.record(symbol, "POSITION_SIZING", true, "Quantity=" + qty);

            // ── GATE 5: Margin Check (real Zerodha API) ──
            BigDecimal estimatedCost = getRealMarginRequired(symbol,
                    isLong ? Constants.TRANSACTION_TYPE_BUY : Constants.TRANSACTION_TYPE_SELL, qty, entry);
            var marginResult = marginGuard.checkSufficientMargin(estimatedCost, "DUAL_ENTRY_STRATEGY");
            if (!marginResult.sufficient()) {
                gateStatusService.record(symbol, "MARGIN_CHECK", false, "Insufficient margin: need ~Rs." + estimatedCost);
                throw new DualEntryStrategyException(symbol + " - MARGIN_CHECK FAILED: insufficient margin");
            }
            gateStatusService.record(symbol, "MARGIN_CHECK", true, "Sufficient margin confirmed");
            positionRegistry.checkAndWarnIfHeldElsewhere(symbol, "DUAL_ENTRY_STRATEGY");

            // ── GATE 6: Fresh Price Check ──
            double freshLtp = fetchLtp(symbol);
            double reversalThreshold = riskPerShare * 0.3;
            boolean alreadyReversing = isLong ? freshLtp < entry - reversalThreshold
                    : freshLtp > entry + reversalThreshold;
            if (alreadyReversing) {
                gateStatusService.record(symbol, "FRESH_PRICE_CHECK", false, String.format(
                        "Price moved %.2f of %.2f risk against the trade", Math.abs(freshLtp - entry), riskPerShare));
                throw new DualEntryStrategyException(symbol + " - FRESH_PRICE_CHECK FAILED: price already reversed");
            }
            gateStatusService.record(symbol, "FRESH_PRICE_CHECK", true, "Price has not reversed");

            log.info("[DUAL-ENTRY-TRADE] {} ALL 6 GATES PASSED - placing {} order (order block {}-{})",
                    symbol, direction, zoneLow, zoneHigh);

            String orderId = placeMarketOrder(symbol, isLong ? Constants.TRANSACTION_TYPE_BUY
                    : Constants.TRANSACTION_TYPE_SELL, qty);
            FillResult fill = pollForFill(orderId);
            if (!fill.filled()) {
                throw new DualEntryStrategyException(symbol + " - order placed but fill not confirmed, orderId=" + orderId);
            }

            // Recalculate from the REAL fill: stop stays at the structural
            // level beyond the order block; target is the swing extreme, or
            // minRewardRisk x R if the fill already moved past it.
            double realEntry = fill.avgPrice();
            int realQty = fill.filledQty();
            double realRisk = isLong ? realEntry - stop : stop - realEntry;
            if (realRisk <= 0) realRisk = riskPerShare; // fill slipped past the stop level - keep planned distance
            double realStopLoss = isLong ? realEntry - realRisk : realEntry + realRisk;
            double minTarget = isLong ? realEntry + realRisk * config.getMinRewardRisk()
                    : realEntry - realRisk * config.getMinRewardRisk();
            double realTarget = isLong ? Math.max(signal.swingTarget(), minTarget)
                    : Math.min(signal.swingTarget(), minTarget);

            positionRegistry.registerPosition(symbol, "DUAL_ENTRY_STRATEGY");

            DualEntryTrade trade = DualEntryTrade.builder()
                    .symbol(symbol).sector(candidate.getSector()).sectorRank(candidate.getSectorRank())
                    .direction(direction).entryMode(ENTRY_MODE)
                    .entryPrice(BigDecimal.valueOf(realEntry).setScale(2, RoundingMode.HALF_UP))
                    .stopLoss(BigDecimal.valueOf(realStopLoss).setScale(2, RoundingMode.HALF_UP))
                    .target(BigDecimal.valueOf(realTarget).setScale(2, RoundingMode.HALF_UP))
                    // OB zone stored in the existing consolidation columns - drives the
                    // trailing-stop distance and the dashboard, no schema change needed.
                    .consolidationHigh(BigDecimal.valueOf(zoneHigh).setScale(2, RoundingMode.HALF_UP))
                    .consolidationLow(BigDecimal.valueOf(zoneLow).setScale(2, RoundingMode.HALF_UP))
                    .quantity(realQty).entryOrderId(orderId).build();

            DualEntryTrade saved = repository.save(trade);
            log.info("[DUAL-ENTRY-TRADE] ENTRY CONFIRMED: {} {} {} qty={} entry={} sl={} target={}",
                    ENTRY_MODE, direction, symbol, realQty, realEntry, realStopLoss, realTarget);
            return saved;

        } catch (DualEntryStrategyException e) {
            throw e;
        } catch (KiteException | Exception e) {
            throw new DualEntryStrategyException("Order placement failed for " + symbol, e);
        }
    }

    public boolean exitTrade(DualEntryTrade trade, String reason) {
        boolean isLong = "LONG".equals(trade.getDirection());
        try {
            // Broker-position check: never send an exit for shares that are no longer held
            // (e.g. closed manually in Kite) - that order would open a REVERSE position.
            int exitQty = trade.getQuantity();
            Integer net = brokerNetMisQuantity(trade.getSymbol());   // null = positions not readable
            if (net != null && net == 0) {
                double px = safeLtp(trade.getSymbol(), trade.getStopLoss() != null
                        ? trade.getStopLoss().doubleValue() : trade.getEntryPrice().doubleValue());
                repository.markClosed(trade.getTradeId(), BigDecimal.valueOf(px).setScale(2, RoundingMode.HALF_UP),
                        null, reason + "_ALREADY_CLOSED");
                positionRegistry.releasePosition(trade.getSymbol(), "DUAL_ENTRY_STRATEGY");
                log.warn("[DUAL-ENTRY-TRADE] {} has no open MIS position at the broker - closed in records " +
                        "only, NO exit order sent ({}), recorded at LTP {}", trade.getSymbol(), reason, px);
                return true;
            }
            if (net != null) {
                int heldOurWay = isLong ? net : -net;
                if (heldOurWay > 0 && heldOurWay < exitQty) {
                    log.warn("[DUAL-ENTRY-TRADE] {} broker holds only {} of {} - exiting {} only",
                            trade.getSymbol(), heldOurWay, exitQty, heldOurWay);
                    exitQty = heldOurWay;
                }
            }
            String orderId = placeMarketOrder(trade.getSymbol(),
                    isLong ? Constants.TRANSACTION_TYPE_SELL : Constants.TRANSACTION_TYPE_BUY, exitQty);
            FillResult fill = pollForFill(orderId);
            double exitPrice = fill.filled() ? fill.avgPrice() : fetchLtp(trade.getSymbol());
            repository.markClosed(trade.getTradeId(), BigDecimal.valueOf(exitPrice).setScale(2, RoundingMode.HALF_UP),
                    orderId, reason);
            positionRegistry.releasePosition(trade.getSymbol(), "DUAL_ENTRY_STRATEGY");
            log.info("[DUAL-ENTRY-TRADE] EXIT: {} qty={} reason={} exitPrice={}",
                    trade.getSymbol(), exitQty, reason, exitPrice);
            return true;
        } catch (KiteException | Exception e) {
            log.error("[DUAL-ENTRY-TRADE] Exit FAILED for {} ({}): {} - will retry next cycle",
                    trade.getSymbol(), reason, e.getMessage());
            return false;
        }
    }

    /**
     * Net MIS quantity the broker holds for this NSE symbol (positive = long, negative = short),
     * or null if positions cannot be read - the exit then proceeds exactly as before.
     */
    private Integer brokerNetMisQuantity(String symbol) {
        try {
            Map<String, List<com.zerodhatech.models.Position>> positions = kiteConnect.getPositions();
            if (positions == null || positions.get("net") == null) return null;
            int net = 0;
            for (com.zerodhatech.models.Position p : positions.get("net")) {
                if (symbol.equals(p.tradingSymbol) && Constants.EXCHANGE_NSE.equals(p.exchange)
                        && Constants.PRODUCT_MIS.equals(p.product)) {
                    net += p.netQuantity;
                }
            }
            return net;
        } catch (KiteException | Exception e) {
            log.warn("[DUAL-ENTRY-TRADE] Positions unavailable for {} - exiting the recorded quantity: {}",
                    symbol, e.getMessage());
            return null;
        }
    }

    private double safeLtp(String symbol, double fallback) {
        try {
            double ltp = fetchLtp(symbol);
            return ltp > 0 ? ltp : fallback;
        } catch (KiteException | Exception e) {
            return fallback;
        }
    }

    public DualEntryTrade checkAndUpdateTrailingStop(DualEntryTrade trade, double currentPrice) {
        boolean isLong = "LONG".equals(trade.getDirection());
        double target = trade.getTarget().doubleValue();
        boolean targetReached = isLong ? currentPrice >= target : currentPrice <= target;
        if (!targetReached && !trade.isTrailingActive()) return trade;
        double consolRange = trade.getConsolidationHigh().doubleValue() - trade.getConsolidationLow().doubleValue();
        double trailDistance = consolRange * config.getTrailingStopConsolidationRangeMultiple();
        double newTrailStop = isLong ? currentPrice - trailDistance : currentPrice + trailDistance;
        double currentStop = trade.getCurrentTrailStop() != null ? trade.getCurrentTrailStop().doubleValue()
                : trade.getStopLoss().doubleValue();
        boolean shouldUpdate = isLong ? newTrailStop > currentStop : newTrailStop < currentStop;
        if (shouldUpdate) {
            BigDecimal newStopBd = BigDecimal.valueOf(newTrailStop).setScale(2, RoundingMode.HALF_UP);
            repository.updateTrailingStop(trade.getTradeId(), newStopBd);
            return trade.toBuilder().trailingActive(true).currentTrailStop(newStopBd).build();
        }
        return trade;
    }

    public DualEntryTrade monitorActiveTrade(DualEntryTrade trade) {
        try {
            double ltp = fetchLtp(trade.getSymbol());
            if (ltp <= 0) return trade;
            boolean isLong = "LONG".equals(trade.getDirection());
            double sl = trade.getStopLoss().doubleValue();
            double trailStop = trade.getCurrentTrailStop() != null ? trade.getCurrentTrailStop().doubleValue() : sl;
            boolean slHit = isLong ? ltp <= trailStop : ltp >= trailStop;
            if (slHit) {
                boolean exited = exitTrade(trade, trade.isTrailingActive() ? "TRAILING_STOP_HIT" : "SL_HIT");
                return exited ? null : trade;
            }
            return checkAndUpdateTrailingStop(trade, ltp);
        } catch (KiteException | Exception e) {
            return trade;
        }
    }

    private BigDecimal getRealMarginRequired(String symbol, String txType, int qty, double price) {
        try {
            var params = new com.zerodhatech.models.MarginCalculationParams();
            params.tradingSymbol = symbol; params.exchange = Constants.EXCHANGE_NSE;
            params.transactionType = txType; params.variety = Constants.VARIETY_REGULAR;
            params.product = Constants.PRODUCT_MIS; params.orderType = Constants.ORDER_TYPE_MARKET;
            params.quantity = qty; params.price = 0; params.triggerPrice = 0;
            var results = kiteConnect.getMarginCalculation(java.util.List.of(params));
            if (results != null && !results.isEmpty() && results.get(0).total > 0) {
                return BigDecimal.valueOf(results.get(0).total);
            }
        } catch (KiteException | Exception e) {
            log.warn("[DUAL-ENTRY-TRADE] Real margin calc failed for {}, falling back: {}", symbol, e.getMessage());
        }
        return BigDecimal.valueOf(price).multiply(BigDecimal.valueOf(qty));
    }

    private double fetchLtp(String symbol) throws KiteException, java.io.IOException, org.json.JSONException {
        Map<String, Quote> quotes = kiteConnect.getQuote(new String[]{"NSE:" + symbol});
        Quote q = quotes.get("NSE:" + symbol);
        return q != null ? q.lastPrice : 0.0;
    }

    private String placeMarketOrder(String symbol, String txType, int qty)
            throws KiteException, java.io.IOException, org.json.JSONException {
        OrderParams p = new OrderParams();
        p.tradingsymbol = symbol; p.exchange = "NSE"; p.transactionType = txType;
        p.quantity = qty; p.orderType = Constants.ORDER_TYPE_MARKET; p.product = Constants.PRODUCT_MIS;
        p.validity = Constants.VALIDITY_DAY; p.marketProtection = -1;
        Order order = kiteConnect.placeOrder(p, Constants.VARIETY_REGULAR);
        return order.orderId;
    }
}