package com.trading.rallyday.config;

import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.stereotype.Component;

import java.time.LocalTime;

/**
 * RallyDayConfig - settings for the independent "Rally of the Day" strategy.
 * Own YAML namespace (rally-day.*); shares nothing with any other strategy.
 * Written without Lombok on purpose (explicit getters/setters).
 */
@Component
@ConfigurationProperties(prefix = "rally-day")
public class RallyDayConfig {

    /** Live from first deploy (explicit user decision). */
    private boolean enabled = true;
    private double capital = 10000.0;           // seed only - the dashboard value is used after first start
    private double riskPct = 0.5;               // % of capital risked per trade (two slots: LONG + SHORT)

    // ── Timing (IST) ──
    private LocalTime marketOpen = LocalTime.of(9, 15);
    private LocalTime pickStartTime = LocalTime.of(10, 0);
    private LocalTime entryCutoffTime = LocalTime.of(14, 30);
    private LocalTime forceExitTime = LocalTime.of(15, 15);
    private int selectionIntervalMinutes = 5;

    // ── Hard gates ──
    private double minTurnoverCr = 20.0;        // H2: 20-day average daily turnover (crore)
    private double minPrice = 50.0;             // H3
    private double maxPrice = 10000.0;          // H3
    private double minCircuitRoomPct = 2.0;     // H4
    private double minMovePct = 1.5;            // H5
    private double minRvol = 2.5;               // H6
    private double minTimeAboveVwap = 0.75;     // H7
    private double holdOpenAtr = 0.3;           // H8: max excursion beyond the open, in 5-min ATRs ...
    private double holdOpenRangePct = 0.2;      // ... or this share of today's range, whichever is larger
    private double minRangePosition = 0.70;     // H9 (SHORT uses 1 - this)
    private double minRoomR = 3.0;              // H11 / entry room check
    private double roomEstRiskAtr = 1.0;        // H11: estimated risk before entry = 1 x 5-min ATR
    // Order-book SCORE (8 points, no hard gate): whole-book total buy qty vs total sell qty
    // (Kite totalBuyQuantity / totalSellQuantity), our side / other side, last 5 minutes.
    // 0 points at this ratio, full points at this ratio + 1.5.
    private double totalBookMinRatioLong = 2.5;   // LONG: score starts at total buy : total sell 2.5
    private double totalBookMinRatioShort = 1.5;  // SHORT: score starts at total sell : total buy 1.5
    private int shortlistSize = 30;

    // ── Pick ──
    private double minPickScore = 60.0;
    private double minPickLead = 8.0;

    // ── Score weights (must add up to 100) ──
    private double weightRvol = 15, weightFlow = 15, weightStaircase = 12, weightPullback = 12, weightRelStrength = 12,
            weightNews = 10, weightIbBreakout = 8, weightBook = 8, weightPriorDay = 8;

    // ── Entry ──
    private int maxEntriesPerStock = 3;
    private double dailyLossLimitR = 2.0;       // stop for the day at -2R realised
    private double maxChaseAtr = 1.0;           // E4: entry within 1 x 5-min ATR of VWAP
    private double stopBufferAtr = 0.3;
    private double absorbNearLevelAtr = 0.5;
    private int flowMinMinutes = 10;
    private int absorbWindowMinutes = 10;
    private int absorbMinMinutes = 2;
    private double absorbVolumeMultiple = 1.5;
    private double flipDeltaPct = 0.6;
    private int flipLookbackMinutes = 2;
    private double bookVetoRatio = 3.0;         // E7: opposite side's TOTAL quantity >= 3:1 ...
    private double bookVetoPersistence = 0.8;   // ... in >= 80% of samples, with delta also against

    // ── Exits ── fixed stop-loss and fixed target only (no breakeven, no partial, no trailing)
    private double targetR = 1.5;               // target = entry +/- targetR x initial risk
    /** Stop-loss distance (all entry checks run the same in both modes):
     *  STRUCTURE  - below the pullback low (above the high for a SHORT) - stopBufferAtr x ATR
     *               (the previous behaviour, and the default if unset).
     *  PRICE_TIER - the AI engine's price-based % of price (RallyIndicators.priceTierStopPct:
     *               2.0% up to Rs.130 ... 0.5% above Rs.1200), same table as Momentum and AI. */
    private String stopMode = "STRUCTURE";

    // ── Orders ──
    private long orderPollIntervalMs = 3000;
    private int orderPollMaxAttempts = 10;

    public boolean isEnabled() { return enabled; }
    public void setEnabled(boolean v) { enabled = v; }
    public double getCapital() { return capital; }
    public void setCapital(double v) { capital = v; }
    public double getRiskPct() { return riskPct; }
    public void setRiskPct(double v) { riskPct = v; }
    public double getHoldOpenRangePct() { return holdOpenRangePct; }
    public void setHoldOpenRangePct(double v) { holdOpenRangePct = v; }
    public LocalTime getMarketOpen() { return marketOpen; }
    public void setMarketOpen(LocalTime v) { marketOpen = v; }
    public LocalTime getPickStartTime() { return pickStartTime; }
    public void setPickStartTime(LocalTime v) { pickStartTime = v; }
    public LocalTime getEntryCutoffTime() { return entryCutoffTime; }
    public void setEntryCutoffTime(LocalTime v) { entryCutoffTime = v; }
    public LocalTime getForceExitTime() { return forceExitTime; }
    public void setForceExitTime(LocalTime v) { forceExitTime = v; }
    public int getSelectionIntervalMinutes() { return selectionIntervalMinutes; }
    public void setSelectionIntervalMinutes(int v) { selectionIntervalMinutes = v; }
    public double getMinTurnoverCr() { return minTurnoverCr; }
    public void setMinTurnoverCr(double v) { minTurnoverCr = v; }
    public double getMinPrice() { return minPrice; }
    public void setMinPrice(double v) { minPrice = v; }
    public double getMaxPrice() { return maxPrice; }
    public void setMaxPrice(double v) { maxPrice = v; }
    public double getMinCircuitRoomPct() { return minCircuitRoomPct; }
    public void setMinCircuitRoomPct(double v) { minCircuitRoomPct = v; }
    public double getMinMovePct() { return minMovePct; }
    public void setMinMovePct(double v) { minMovePct = v; }
    public double getMinRvol() { return minRvol; }
    public void setMinRvol(double v) { minRvol = v; }
    public double getMinTimeAboveVwap() { return minTimeAboveVwap; }
    public void setMinTimeAboveVwap(double v) { minTimeAboveVwap = v; }
    public double getHoldOpenAtr() { return holdOpenAtr; }
    public void setHoldOpenAtr(double v) { holdOpenAtr = v; }
    public double getMinRangePosition() { return minRangePosition; }
    public void setMinRangePosition(double v) { minRangePosition = v; }
    public double getMinRoomR() { return minRoomR; }
    public void setMinRoomR(double v) { minRoomR = v; }
    public double getRoomEstRiskAtr() { return roomEstRiskAtr; }
    public void setRoomEstRiskAtr(double v) { roomEstRiskAtr = v; }
    public double getTotalBookMinRatioLong() { return totalBookMinRatioLong; }
    public void setTotalBookMinRatioLong(double v) { totalBookMinRatioLong = v; }
    public double getTotalBookMinRatioShort() { return totalBookMinRatioShort; }
    public void setTotalBookMinRatioShort(double v) { totalBookMinRatioShort = v; }
    public int getShortlistSize() { return shortlistSize; }
    public void setShortlistSize(int v) { shortlistSize = v; }
    public double getMinPickScore() { return minPickScore; }
    public void setMinPickScore(double v) { minPickScore = v; }
    public double getMinPickLead() { return minPickLead; }
    public void setMinPickLead(double v) { minPickLead = v; }
    public double getWeightRvol() { return weightRvol; }
    public void setWeightRvol(double v) { weightRvol = v; }
    public double getWeightFlow() { return weightFlow; }
    public void setWeightFlow(double v) { weightFlow = v; }
    public double getWeightStaircase() { return weightStaircase; }
    public void setWeightStaircase(double v) { weightStaircase = v; }
    public double getWeightPullback() { return weightPullback; }
    public void setWeightPullback(double v) { weightPullback = v; }
    public double getWeightRelStrength() { return weightRelStrength; }
    public void setWeightRelStrength(double v) { weightRelStrength = v; }
    public double getWeightNews() { return weightNews; }
    public void setWeightNews(double v) { weightNews = v; }
    public double getWeightIbBreakout() { return weightIbBreakout; }
    public void setWeightIbBreakout(double v) { weightIbBreakout = v; }
    public double getWeightBook() { return weightBook; }
    public void setWeightBook(double v) { weightBook = v; }
    public double getWeightPriorDay() { return weightPriorDay; }
    public void setWeightPriorDay(double v) { weightPriorDay = v; }
    public int getMaxEntriesPerStock() { return maxEntriesPerStock; }
    public void setMaxEntriesPerStock(int v) { maxEntriesPerStock = v; }
    public double getDailyLossLimitR() { return dailyLossLimitR; }
    public void setDailyLossLimitR(double v) { dailyLossLimitR = v; }
    public double getMaxChaseAtr() { return maxChaseAtr; }
    public void setMaxChaseAtr(double v) { maxChaseAtr = v; }
    public double getStopBufferAtr() { return stopBufferAtr; }
    public void setStopBufferAtr(double v) { stopBufferAtr = v; }
    public double getAbsorbNearLevelAtr() { return absorbNearLevelAtr; }
    public void setAbsorbNearLevelAtr(double v) { absorbNearLevelAtr = v; }
    public int getFlowMinMinutes() { return flowMinMinutes; }
    public void setFlowMinMinutes(int v) { flowMinMinutes = v; }
    public int getAbsorbWindowMinutes() { return absorbWindowMinutes; }
    public void setAbsorbWindowMinutes(int v) { absorbWindowMinutes = v; }
    public int getAbsorbMinMinutes() { return absorbMinMinutes; }
    public void setAbsorbMinMinutes(int v) { absorbMinMinutes = v; }
    public double getAbsorbVolumeMultiple() { return absorbVolumeMultiple; }
    public void setAbsorbVolumeMultiple(double v) { absorbVolumeMultiple = v; }
    public double getFlipDeltaPct() { return flipDeltaPct; }
    public void setFlipDeltaPct(double v) { flipDeltaPct = v; }
    public int getFlipLookbackMinutes() { return flipLookbackMinutes; }
    public void setFlipLookbackMinutes(int v) { flipLookbackMinutes = v; }
    public double getBookVetoRatio() { return bookVetoRatio; }
    public void setBookVetoRatio(double v) { bookVetoRatio = v; }
    public double getBookVetoPersistence() { return bookVetoPersistence; }
    public void setBookVetoPersistence(double v) { bookVetoPersistence = v; }
    public double getTargetR() { return targetR; }
    public String getStopMode() { return stopMode; }
    public void setStopMode(String v) { stopMode = v; }
    public boolean isPriceTierStop() { return "PRICE_TIER".equalsIgnoreCase(stopMode); }
    public void setTargetR(double v) { targetR = v; }
    public long getOrderPollIntervalMs() { return orderPollIntervalMs; }
    public void setOrderPollIntervalMs(long v) { orderPollIntervalMs = v; }
    public int getOrderPollMaxAttempts() { return orderPollMaxAttempts; }
    public void setOrderPollMaxAttempts(int v) { orderPollMaxAttempts = v; }
}