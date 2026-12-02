package com.trading.rallyday.domain;

import java.time.LocalDate;
import java.time.LocalDateTime;

/** One Rally of the Day trade (mutable, managed by RallyTradingService). */
public class RallyTrade {
    public String tradeId;
    public String symbol;
    public String side;            // LONG / SHORT
    public int entryNo;            // 1, 2 or 3 for this stock today
    public String levelName;       // VWAP, EMA20, FIRST_HOUR_HIGH, ORDER_BLOCK ...
    public double levelPrice;
    public double score;
    public double entryPrice;
    public double initialStop;
    public double stopLoss;        // current stop (breakeven / trail)
    public double initialRisk;     // per share
    public int quantity;
    public int remainingQty;
    public boolean breakevenDone;
    public boolean partialDone;
    public double realizedPnl;
    public String entryOrderId;
    public double exitPrice;
    public String exitReason;
    public String status;          // ACTIVE / CLOSED
    public LocalDate tradeDate;
    public LocalDateTime entryTime;
    public LocalDateTime exitTime;

    public boolean isLong() { return "LONG".equals(side); }

    /** Realised R of the whole trade (only meaningful once closed). */
    public double rMultiple() {
        return initialRisk > 0 && quantity > 0 ? realizedPnl / (initialRisk * quantity) : 0;
    }
}