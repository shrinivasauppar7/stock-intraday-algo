package com.trading.swing.retest.domain;

import lombok.Builder;
import lombok.Getter;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.time.LocalDateTime;

/**
 * SwingRetestTrade — one intraday daily-level retest trade. Own table
 * (swing_retest_trades); nothing shared with any other strategy.
 */
@Getter
@Builder(toBuilder = true)
public class SwingRetestTrade {
    private String tradeId;
    private String symbol;
    private String sector;
    private Integer sectorRank;
    private String direction;          // LONG or SHORT
    private String levelName;          // e.g. DAILY_SR, YEAR_HIGH, YEAR_LOW (older trades: PDH, PDL, PWH, PWL)
    private BigDecimal levelPrice;
    private int retestNo;              // 1, 2 or 3
    private BigDecimal entryPrice;
    private BigDecimal initialStop;
    private BigDecimal stopLoss;       // current stop (moves to breakeven, then trails)
    private BigDecimal target;
    private int quantity;              // filled at entry
    private int remainingQty;          // after the partial exit
    private boolean partialDone;
    private BigDecimal realizedPnl;    // booked so far (partial + final)
    private String entryOrderId;
    private BigDecimal exitPrice;
    private String exitReason;
    private String status;             // ACTIVE, CLOSED
    private LocalDate tradeDate;
    private LocalDateTime entryTime;
    private LocalDateTime exitTime;
}