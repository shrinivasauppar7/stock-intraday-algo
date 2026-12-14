package com.trading.swing.retest.config;

import lombok.Getter;
import lombok.Setter;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.stereotype.Component;

import java.time.LocalTime;

/**
 * SwingRetestConfig — configuration for the intraday DAILY-LEVEL RETEST
 * strategy that replaces the old Manual/Auto Swing module (per explicit
 * user request). Own YAML namespace (swing-retest.*), zero shared fields
 * with Momentum, Dual Entry or any other strategy.
 */
@Component
@ConfigurationProperties(prefix = "swing-retest")
@Getter
@Setter
public class SwingRetestConfig {

    /** Live from first deploy, per explicit user decision. */
    private boolean enabled = true;

    private double capital = 10000.0;
    private int maxTradesPerDay = 3;           // one open at a time

    // ── Timing (IST) ──
    private LocalTime selectionTime = LocalTime.of(9, 25);   // same as Momentum's selection
    private LocalTime entryCutoffTime = LocalTime.of(14, 45); // no new entries after this
    private LocalTime forceExitTime = LocalTime.of(15, 10); // forced exit of any open trade
    private long rescanIntervalMinutes = 15;

    // ── Daily levels ──
    // MAJOR levels only, from about ONE YEAR of daily candles: strong daily S/R zones and the
    // 52-week high/low. Previous-day and previous-week high/low are switched off (no previous close).
    private int levelLookbackDays = 250;         // major daily S/R search window (~1 year of trading days)
    private boolean includeYearHighLow = true;   // 52-week high / low over the same window are levels
    private boolean usePrevDayLevels = false;    // previous day's high/low (PDH/PDL) - off
    private boolean usePrevWeekLevels = false;   // previous week's high/low (PWH/PWL) - off
    private int pivotStrength = 3;               // swing pivot = higher/lower than 3 days on each side
    private int minLevelTouches = 3;             // a major S/R zone needs >= 3 pivots
    private double levelMergeDailyAtr = 0.3;     // levels closer than 0.3 x daily ATR are merged

    // ── Retest rules (multiples of the 5-min ATR) ──
    private int minIntradayCandles = 6;          // need 30 min of candles for ATR/VWAP
    private double armAtr = 0.2;                 // level is "flipped" after a close 0.2 ATR beyond it
    private double retestToleranceAtr = 0.15;    // a wick within 0.15 ATR of the level counts as a touch
    private double killAtr = 0.3;                // a close 0.3 ATR through the level kills it for the day
    private int maxRetestsPerLevel = 3;
    private double maxRetestVolumeMultiple = 1.5; // retest candle volume <= 1.5 x recent average
    private double rejectionCloseStrength = 0.5;  // close in the favourable half of the candle

    // ── Risk / exits ──
    // Fixed stop-loss and fixed target only (same 1:1.5 risk-reward as Momentum):
    // no partial booking, no breakeven move, no trailing. Exit = stop, target or forceExitTime.
    private double stopAtr = 0.3;                // stop = level -/+ 0.3 x 5-min ATR (or beyond the wick)
    private double minRoomR = 1.5;               // next daily level must be >= 1.5R away (entry filter only)
    private double targetR = 1.5;                // target = entry +/- 1.5 x risk, always

    private long orderPollIntervalMs = 3000;
    private int orderPollMaxAttempts = 10;
}