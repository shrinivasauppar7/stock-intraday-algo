package com.trading.swing.retest.repository;

import com.trading.swing.retest.domain.SwingRetestTrade;
import lombok.extern.slf4j.Slf4j;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowMapper;
import org.springframework.stereotype.Repository;

import jakarta.annotation.PostConstruct;
import java.math.BigDecimal;
import java.sql.Timestamp;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.util.List;
import java.util.UUID;

/**
 * SwingRetestTradeRepository — self-healing table for the intraday
 * daily-level retest strategy. The old manual-swing tables are left in
 * the database untouched (history is kept); nothing reads them anymore.
 */
@Repository
@Slf4j
public class SwingRetestTradeRepository {

    private static final ZoneId IST = ZoneId.of("Asia/Kolkata");
    private final JdbcTemplate jdbc;

    public SwingRetestTradeRepository(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    @PostConstruct
    public void ensureTableExists() {
        jdbc.execute("""
            CREATE TABLE IF NOT EXISTS swing_retest_trades (
                trade_id        VARCHAR(40)   NOT NULL PRIMARY KEY,
                symbol          VARCHAR(30)   NOT NULL,
                sector          VARCHAR(60)   NOT NULL,
                sector_rank     INT           NOT NULL,
                direction       VARCHAR(6)    NOT NULL,
                level_name      VARCHAR(20)   NOT NULL,
                level_price     DECIMAL(12,2) NOT NULL,
                retest_no       INT           NOT NULL,
                entry_price     DECIMAL(12,2) NOT NULL,
                initial_stop    DECIMAL(12,2) NOT NULL,
                stop_loss       DECIMAL(12,2) NOT NULL,
                target          DECIMAL(12,2) NOT NULL,
                quantity        INT           NOT NULL,
                remaining_qty   INT           NOT NULL,
                partial_done    BOOLEAN       NOT NULL DEFAULT FALSE,
                realized_pnl    DECIMAL(14,2) NOT NULL DEFAULT 0,
                entry_order_id  VARCHAR(40),
                exit_price      DECIMAL(12,2),
                exit_reason     VARCHAR(40),
                status          VARCHAR(10)   NOT NULL,
                trade_date      DATE          NOT NULL,
                entry_time      TIMESTAMP     NOT NULL,
                exit_time       TIMESTAMP
            )
            """);
    }

    private static final RowMapper<SwingRetestTrade> MAPPER = (rs, i) -> SwingRetestTrade.builder()
            .tradeId(rs.getString("trade_id")).symbol(rs.getString("symbol"))
            .sector(rs.getString("sector")).sectorRank(rs.getInt("sector_rank"))
            .direction(rs.getString("direction")).levelName(rs.getString("level_name"))
            .levelPrice(rs.getBigDecimal("level_price")).retestNo(rs.getInt("retest_no"))
            .entryPrice(rs.getBigDecimal("entry_price")).initialStop(rs.getBigDecimal("initial_stop"))
            .stopLoss(rs.getBigDecimal("stop_loss")).target(rs.getBigDecimal("target"))
            .quantity(rs.getInt("quantity")).remainingQty(rs.getInt("remaining_qty"))
            .partialDone(rs.getBoolean("partial_done")).realizedPnl(rs.getBigDecimal("realized_pnl"))
            .entryOrderId(rs.getString("entry_order_id")).exitPrice(rs.getBigDecimal("exit_price"))
            .exitReason(rs.getString("exit_reason")).status(rs.getString("status"))
            .tradeDate(rs.getDate("trade_date").toLocalDate())
            .entryTime(rs.getTimestamp("entry_time").toLocalDateTime())
            .exitTime(rs.getTimestamp("exit_time") != null ? rs.getTimestamp("exit_time").toLocalDateTime() : null)
            .build();

    public SwingRetestTrade save(SwingRetestTrade t) {
        String id = UUID.randomUUID().toString();
        LocalDateTime now = LocalDateTime.now(IST);
        jdbc.update("""
            INSERT INTO swing_retest_trades
            (trade_id, symbol, sector, sector_rank, direction, level_name, level_price, retest_no,
             entry_price, initial_stop, stop_loss, target, quantity, remaining_qty, partial_done,
             realized_pnl, entry_order_id, status, trade_date, entry_time)
            VALUES (?,?,?,?,?,?,?,?,?,?,?,?,?,?, FALSE, 0, ?, 'ACTIVE', ?, ?)
            """, id, t.getSymbol(), t.getSector(), t.getSectorRank(), t.getDirection(), t.getLevelName(),
                t.getLevelPrice(), t.getRetestNo(), t.getEntryPrice(), t.getInitialStop(), t.getStopLoss(),
                t.getTarget(), t.getQuantity(), t.getRemainingQty(), t.getEntryOrderId(),
                LocalDate.now(IST), Timestamp.valueOf(now));
        return t.toBuilder().tradeId(id).status("ACTIVE").partialDone(false).realizedPnl(BigDecimal.ZERO)
                .tradeDate(LocalDate.now(IST)).entryTime(now).build();
    }

    public void updateStop(String tradeId, BigDecimal newStop) {
        jdbc.update("UPDATE swing_retest_trades SET stop_loss = ? WHERE trade_id = ?", newStop, tradeId);
    }

    public void markPartial(String tradeId, int remainingQty, BigDecimal newStop, BigDecimal realizedPnl) {
        jdbc.update("UPDATE swing_retest_trades SET partial_done = TRUE, remaining_qty = ?, stop_loss = ?, " +
                "realized_pnl = ? WHERE trade_id = ?", remainingQty, newStop, realizedPnl, tradeId);
    }

    public void markClosed(String tradeId, BigDecimal exitPrice, String reason, BigDecimal realizedPnl) {
        jdbc.update("UPDATE swing_retest_trades SET status = 'CLOSED', remaining_qty = 0, exit_price = ?, " +
                        "exit_reason = ?, realized_pnl = ?, exit_time = ? WHERE trade_id = ?", exitPrice, reason,
                realizedPnl, Timestamp.valueOf(LocalDateTime.now(IST)), tradeId);
    }

    public List<SwingRetestTrade> findActive() {
        return jdbc.query("SELECT * FROM swing_retest_trades WHERE status = 'ACTIVE' ORDER BY entry_time", MAPPER);
    }

    public List<SwingRetestTrade> findToday() {
        return jdbc.query("SELECT * FROM swing_retest_trades WHERE trade_date = ? ORDER BY entry_time DESC",
                MAPPER, LocalDate.now(IST));
    }
}