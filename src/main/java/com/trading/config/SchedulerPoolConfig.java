package com.trading.config;

import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.scheduling.concurrent.ThreadPoolTaskScheduler;

/**
 * Scheduler threads for @Scheduled jobs.
 *
 * WHY: the app defines several TaskScheduler beans (manual-swing, hero-zero)
 * but none named "taskScheduler". In that case Spring does not create its
 * default pool and runs EVERY plain @Scheduled job in the whole app on ONE
 * fallback thread. A single slow job (a long API/Redis loop, a hung HTTP call)
 * then freezes all the others - market phase stuck at PRE_OPEN, Momentum's
 * 9:25 selection never running, AI/News jobs not running.
 *
 *  - "taskScheduler" (8 threads): the default for every @Scheduled job that
 *    does not name a scheduler. One slow job now only occupies one thread.
 *    A periodic job still never overlaps with itself (Spring guarantee).
 *  - "momentumTaskScheduler" / "dualEntryTaskScheduler" (1 thread each):
 *    the two trading strategies get their own thread, like Swing and
 *    Hero/Zero already do, so nothing else can ever delay their ticks.
 */
@Configuration
public class SchedulerPoolConfig {

    @Bean(name = "taskScheduler")
    public ThreadPoolTaskScheduler taskScheduler() {
        return create(8, "app-scheduler-");
    }

    @Bean(name = "momentumTaskScheduler")
    public ThreadPoolTaskScheduler momentumTaskScheduler() {
        return create(1, "momentum-scheduler-");
    }

    @Bean(name = "dualEntryTaskScheduler")
    public ThreadPoolTaskScheduler dualEntryTaskScheduler() {
        return create(1, "dual-entry-scheduler-");
    }

    private static ThreadPoolTaskScheduler create(int size, String prefix) {
        ThreadPoolTaskScheduler s = new ThreadPoolTaskScheduler();
        s.setPoolSize(size);
        s.setThreadNamePrefix(prefix);
        s.setErrorHandler(t -> org.slf4j.LoggerFactory.getLogger(SchedulerPoolConfig.class)
                .error("[SCHEDULER] Job on {} failed: {}", prefix, t.getMessage(), t));
        s.setWaitForTasksToCompleteOnShutdown(false);
        s.initialize();
        return s;
    }
}