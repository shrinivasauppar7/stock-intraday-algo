package com.trading.swing.retest.repository;

import com.trading.swing.retest.config.SwingRetestConfig;
import lombok.extern.slf4j.Slf4j;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;

import jakarta.annotation.PostConstruct;
import java.math.BigDecimal;

/**
 * SwingRetestCapitalRepository - UI-settable capital for the Swing level-retest strategy, the same
 * single-row-table pattern as MomentumCapitalRepository, in its own table
 * (swing_retest_capital_allocation). The row is seeded ONCE from the current
 * swing-retest.capital config value, so the first deploy keeps
 * exactly the capital already in use; after that the UI value is used.
 */
@Repository
@Slf4j
public class SwingRetestCapitalRepository {

    private final JdbcTemplate jdbc;
    private final BigDecimal defaultCapital;

    public SwingRetestCapitalRepository(JdbcTemplate jdbc, SwingRetestConfig config) {
        this.jdbc = jdbc;
        this.defaultCapital = BigDecimal.valueOf(config.getCapital());
    }

    @PostConstruct
    public void ensureTableExists() {
        jdbc.execute("""
            CREATE TABLE IF NOT EXISTS swing_retest_capital_allocation (
                id                INT PRIMARY KEY DEFAULT 1,
                allocated_capital DECIMAL(12,2) NOT NULL,
                updated_at        TIMESTAMP NOT NULL DEFAULT CURRENT_TIMESTAMP
                                  ON UPDATE CURRENT_TIMESTAMP,
                CONSTRAINT swing_retest_capital_single_row CHECK (id = 1)
            )
            """);
        jdbc.update("INSERT IGNORE INTO swing_retest_capital_allocation (id, allocated_capital) VALUES (1, ?)",
                defaultCapital);
    }

    public BigDecimal getCapital() {
        try {
            BigDecimal c = jdbc.queryForObject(
                    "SELECT allocated_capital FROM swing_retest_capital_allocation WHERE id = 1", BigDecimal.class);
            return c != null ? c : defaultCapital;
        } catch (Exception e) {
            log.warn("[SWING-RETEST-CAPITAL] Failed to read capital - using default Rs.{}: {}", defaultCapital, e.getMessage());
            return defaultCapital;
        }
    }

    public void setCapital(BigDecimal newCapital) {
        jdbc.update("UPDATE swing_retest_capital_allocation SET allocated_capital = ? WHERE id = 1", newCapital);
        log.info("[SWING-RETEST-CAPITAL] Allocated capital updated to Rs.{}", newCapital);
    }
}