package com.trading.rallyday.repository;

import com.trading.rallyday.config.RallyDayConfig;
import jakarta.annotation.PostConstruct;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;

import java.math.BigDecimal;

/**
 * UI-settable capital for Rally of the Day - same single-row pattern as the
 * other strategies, own table rally_day_capital_allocation. Seeded once from
 * rally-day.capital; after that the dashboard value is used.
 */
@Repository
public class RallyCapitalRepository {

    private static final Logger log = LoggerFactory.getLogger(RallyCapitalRepository.class);
    private final JdbcTemplate jdbc;
    private final BigDecimal defaultCapital;

    public RallyCapitalRepository(JdbcTemplate jdbc, RallyDayConfig config) {
        this.jdbc = jdbc;
        this.defaultCapital = BigDecimal.valueOf(config.getCapital());
    }

    @PostConstruct
    public void ensureTable() {
        jdbc.execute("""
            CREATE TABLE IF NOT EXISTS rally_day_capital_allocation (
                id                INT PRIMARY KEY DEFAULT 1,
                allocated_capital DECIMAL(12,2) NOT NULL,
                updated_at        TIMESTAMP NOT NULL DEFAULT CURRENT_TIMESTAMP ON UPDATE CURRENT_TIMESTAMP,
                CONSTRAINT rally_day_capital_single_row CHECK (id = 1)
            )
            """);
        jdbc.update("INSERT IGNORE INTO rally_day_capital_allocation (id, allocated_capital) VALUES (1, ?)", defaultCapital);
    }

    public BigDecimal getCapital() {
        try {
            BigDecimal c = jdbc.queryForObject("SELECT allocated_capital FROM rally_day_capital_allocation WHERE id = 1",
                    BigDecimal.class);
            return c != null ? c : defaultCapital;
        } catch (Exception e) {
            log.warn("[RALLY-CAPITAL] Read failed, using default Rs.{}: {}", defaultCapital, e.getMessage());
            return defaultCapital;
        }
    }

    public void setCapital(BigDecimal c) {
        jdbc.update("UPDATE rally_day_capital_allocation SET allocated_capital = ? WHERE id = 1", c);
        log.info("[RALLY-CAPITAL] Capital updated to Rs.{}", c);
    }
}