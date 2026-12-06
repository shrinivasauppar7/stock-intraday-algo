package com.trading.config;

import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.stereotype.Component;

/**
 * IntradayChargesCalculator - estimated Zerodha charges for one NSE equity
 * INTRADAY (MIS) round trip, for DISPLAY ONLY (net P&L on the dashboard).
 * It is never used in any trading decision.
 *
 * Rates (zerodha.com/charges, equity intraday, checked Dec 2026), all
 * overridable under "intraday-charges" in application.yml:
 *   Brokerage    0.03% or Rs.20 per executed order, whichever is lower (each leg)
 *   STT          0.025% on the sell side (rounded to the nearest rupee)
 *   NSE txn      0.00307% of turnover (buy + sell)
 *   SEBI         Rs.10 per crore of turnover
 *   GST          18% on (brokerage + SEBI + transaction charges)
 *   Stamp duty   0.003% on the buy side
 *
 * Buy value / sell value are per leg: for a LONG the entry is the buy,
 * for a SHORT the entry is the sell. Figures match the contract note to
 * within a few paise-to-rupees (rounding is done by the exchange/broker).
 */
@Component
@ConfigurationProperties(prefix = "intraday-charges")
public class IntradayChargesCalculator {

    private double brokeragePct = 0.03;          // % per executed order
    private double brokerageMaxPerOrder = 20.0;  // Rs cap per executed order
    private double sttSellPct = 0.025;           // % of sell value
    private double exchangeTxnPct = 0.00307;     // % of turnover (NSE)
    private double sebiPerCrore = 10.0;          // Rs per crore of turnover
    private double gstPct = 18.0;                // % of (brokerage + SEBI + txn)
    private double stampBuyPct = 0.003;          // % of buy value

    /** Charge breakdown for one round trip. */
    public record Charges(double brokerage, double stt, double exchangeTxn, double sebi,
                          double gst, double stamp, double total) {}

    /** Round-trip charges for a trade (any direction). */
    public Charges forTrade(String direction, double entryPrice, double exitPrice, int quantity) {
        if (quantity <= 0 || entryPrice <= 0 || exitPrice <= 0) return new Charges(0, 0, 0, 0, 0, 0, 0);
        boolean isLong = !"SHORT".equalsIgnoreCase(direction);
        double buyValue = (isLong ? entryPrice : exitPrice) * quantity;
        double sellValue = (isLong ? exitPrice : entryPrice) * quantity;
        return forValues(buyValue, sellValue);
    }

    /** Round-trip charges from the buy-leg value and sell-leg value. */
    public Charges forValues(double buyValue, double sellValue) {
        double turnover = buyValue + sellValue;
        double brokerage = Math.min(brokerageMaxPerOrder, buyValue * brokeragePct / 100)
                + Math.min(brokerageMaxPerOrder, sellValue * brokeragePct / 100);
        double stt = Math.round(sellValue * sttSellPct / 100);
        double txn = turnover * exchangeTxnPct / 100;
        double sebi = turnover * sebiPerCrore / 1e7;
        double gst = (brokerage + txn + sebi) * gstPct / 100;
        double stamp = buyValue * stampBuyPct / 100;
        double total = brokerage + stt + txn + sebi + gst + stamp;
        return new Charges(r2(brokerage), r2(stt), r2(txn), r2(sebi), r2(gst), r2(stamp), r2(total));
    }

    private static double r2(double v) {
        return Math.round(v * 100.0) / 100.0;
    }

    public double getBrokeragePct() { return brokeragePct; }
    public void setBrokeragePct(double v) { brokeragePct = v; }
    public double getBrokerageMaxPerOrder() { return brokerageMaxPerOrder; }
    public void setBrokerageMaxPerOrder(double v) { brokerageMaxPerOrder = v; }
    public double getSttSellPct() { return sttSellPct; }
    public void setSttSellPct(double v) { sttSellPct = v; }
    public double getExchangeTxnPct() { return exchangeTxnPct; }
    public void setExchangeTxnPct(double v) { exchangeTxnPct = v; }
    public double getSebiPerCrore() { return sebiPerCrore; }
    public void setSebiPerCrore(double v) { sebiPerCrore = v; }
    public double getGstPct() { return gstPct; }
    public void setGstPct(double v) { gstPct = v; }
    public double getStampBuyPct() { return stampBuyPct; }
    public void setStampBuyPct(double v) { stampBuyPct = v; }
}