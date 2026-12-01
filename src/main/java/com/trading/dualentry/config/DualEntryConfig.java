package com.trading.dualentry.config;

import lombok.Getter;
import lombok.Setter;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.stereotype.Component;

import java.time.LocalTime;

/**
 * DualEntryConfig — configuration for the isolated Dual Entry strategy,
 * now ORDER BLOCK + VOLUME PROFILE (per explicit user request).
 *
 * COMPLETELY SEPARATE from MomentumConfig - own YAML namespace
 * (dual-entry-strategy.*), own defaults, zero shared fields. Changing
 * a value here has zero effect on Momentum's own config or behavior.
 */
@Component
@ConfigurationProperties(prefix = "dual-entry-strategy")
@Getter
@Setter
public class DualEntryConfig {

    private boolean enabled = false; // disabled by default - explicit opt-in, same safety
    // posture as every other new strategy this session

    private LocalTime selectionTime = LocalTime.of(9, 25);
    private int topSectorsCount = 2;
    private int topStocksPerSector = 3;

    private double capital = 10000.0;

    // ── Order Block rules ──
    private int obBosLookback = 10;              // impulse must break the high/low of the 10 candles before the OB
    private double obImpulseRangeMultiple = 1.5; // each of the 2 impulse candles >= 1.5x the day's average range
    private double obStopAtrBuffer = 0.15;       // stop = beyond the OB zone by 0.15 x ATR(14)
    private double minRewardRisk = 2.0;          // swing target must be >= 2R away, else skip

    // ── Volume Profile rule ──
    // The OB zone must contain the session POC, or the VAL (LONG) / VAH
    // (SHORT), within this many profile buckets of tolerance.
    private int vpZoneToleranceBuckets = 1;

    private int maxTradesPerDay = 2;
    private double trailingStopConsolidationRangeMultiple = 0.5;

    private long monitoringIntervalMs = 30000;
    private LocalTime forceExitTime = LocalTime.of(15, 15);

    private long orderPollIntervalMs = 3000;
    private int orderPollMaxAttempts = 10;
}