package com.trading.rallyday.repository;

import com.trading.rallyday.domain.RallyTrade;
import jakarta.annotation.PostConstruct;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowMapper;
import org.springframework.stereotype.Repository;

import java.sql.Timestamp;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.util.List;
import java.util.UUID;

/** Own table rally_day_trades (self-creating). Nothing shared with other strategies. */
@Repository
public class RallyTradeRepository {

    private static final ZoneId IST = ZoneId.of("Asia/Kolkata");
    private final JdbcTemplate jdbc;

    public RallyTradeRepository(JdbcTemplate jdbc) { this.jdbc = jdbc; }

    @PostConstruct
    public void ensureTable() {
        jdbc.execute("""
            CREATE TABLE IF NOT EXISTS rally_day_trades (
                trade_id        VARCHAR(40)   NOT NULL PRIMARY KEY,
                symbol          VARCHAR(30)   NOT NULL,
                side            VARCHAR(6)    NOT NULL,
                entry_no        INT           NOT NULL,
                level_name      VARCHAR(20)   NOT NULL,
                level_price     DECIMAL(12,2) NOT NULL,
                score           DECIMAL(6,1)  NOT NULL,
                entry_price     DECIMAL(12,2) NOT NULL,
                initial_stop    DECIMAL(12,2) NOT NULL,
                stop_loss       DECIMAL(12,2) NOT NULL,
                initial_risk    DECIMAL(12,4) NOT NULL,
                quantity        INT           NOT NULL,
                remaining_qty   INT           NOT NULL,
                breakeven_done  BOOLEAN       NOT NULL DEFAULT FALSE,
                partial_done    BOOLEAN       NOT NULL DEFAULT FALSE,
                realized_pnl    DECIMAL(14,2) NOT NULL DEFAULT 0,
                entry_order_id  VARCHAR(40),
                exit_price      DECIMAL(12,2),
                exit_reason     VARCHAR(40),
                status          VARCHAR(10)   NOT NULL,
                trade_date      DATE          NOT NULL,
                entry_time      TIMESTAMP     NOT NULL,
                exit_time       TIMESTAMP NULL
            )
            """);
    }

    private static final RowMapper<RallyTrade> MAPPER = (rs, i) -> {
        RallyTrade t = new RallyTrade();
        t.tradeId = rs.getString("trade_id");
        t.symbol = rs.getString("symbol");
        t.side = rs.getString("side");
        t.entryNo = rs.getInt("entry_no");
        t.levelName = rs.getString("level_name");
        t.levelPrice = rs.getDouble("level_price");
        t.score = rs.getDouble("score");
        t.entryPrice = rs.getDouble("entry_price");
        t.initialStop = rs.getDouble("initial_stop");
        t.stopLoss = rs.getDouble("stop_loss");
        t.initialRisk = rs.getDouble("initial_risk");
        t.quantity = rs.getInt("quantity");
        t.remainingQty = rs.getInt("remaining_qty");
        t.breakevenDone = rs.getBoolean("breakeven_done");
        t.partialDone = rs.getBoolean("partial_done");
        t.realizedPnl = rs.getDouble("realized_pnl");
        t.entryOrderId = rs.getString("entry_order_id");
        t.exitPrice = rs.getDouble("exit_price");
        t.exitReason = rs.getString("exit_reason");
        t.status = rs.getString("status");
        t.tradeDate = rs.getDate("trade_date").toLocalDate();
        t.entryTime = rs.getTimestamp("entry_time").toLocalDateTime();
        Timestamp ex = rs.getTimestamp("exit_time");
        t.exitTime = ex != null ? ex.toLocalDateTime() : null;
        return t;
    };

    public RallyTrade insert(RallyTrade t) {
        t.tradeId = UUID.randomUUID().toString();
        t.status = "ACTIVE";
        t.tradeDate = LocalDate.now(IST);
        t.entryTime = LocalDateTime.now(IST);
        jdbc.update("""
            INSERT INTO rally_day_trades (trade_id, symbol, side, entry_no, level_name, level_price, score,
              entry_price, initial_stop, stop_loss, initial_risk, quantity, remaining_qty, breakeven_done,
              partial_done, realized_pnl, entry_order_id, status, trade_date, entry_time)
            VALUES (?,?,?,?,?,?,?,?,?,?,?,?,?,FALSE,FALSE,0,?,'ACTIVE',?,?)
            """, t.tradeId, t.symbol, t.side, t.entryNo, t.levelName, t.levelPrice, t.score,
                t.entryPrice, t.initialStop, t.stopLoss, t.initialRisk, t.quantity, t.remainingQty,
                t.entryOrderId, t.tradeDate, Timestamp.valueOf(t.entryTime));
        return t;
    }

    /** Persists the managed fields (stop, breakeven/partial flags, remaining qty, realised P&L). */
    public void updateManaged(RallyTrade t) {
        jdbc.update("UPDATE rally_day_trades SET stop_loss = ?, breakeven_done = ?, partial_done = ?, " +
                        "remaining_qty = ?, realized_pnl = ? WHERE trade_id = ?",
                t.stopLoss, t.breakevenDone, t.partialDone, t.remainingQty, t.realizedPnl, t.tradeId);
    }

    public void close(RallyTrade t) {
        jdbc.update("UPDATE rally_day_trades SET status = 'CLOSED', remaining_qty = 0, exit_price = ?, " +
                        "exit_reason = ?, realized_pnl = ?, stop_loss = ?, exit_time = ? WHERE trade_id = ?",
                t.exitPrice, t.exitReason, t.realizedPnl, t.stopLoss, Timestamp.valueOf(LocalDateTime.now(IST)), t.tradeId);
    }

    public List<RallyTrade> findActive() {
        return jdbc.query("SELECT * FROM rally_day_trades WHERE status = 'ACTIVE' ORDER BY entry_time", MAPPER);
    }

    public List<RallyTrade> findToday() {
        return jdbc.query("SELECT * FROM rally_day_trades WHERE trade_date = ? ORDER BY entry_time", MAPPER,
                LocalDate.now(IST));
    }
}