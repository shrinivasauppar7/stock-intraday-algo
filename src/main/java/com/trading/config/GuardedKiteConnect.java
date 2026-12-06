package com.trading.config;

import com.zerodhatech.kiteconnect.KiteConnect;
import com.zerodhatech.kiteconnect.kitehttp.exceptions.KiteException;
import com.zerodhatech.kiteconnect.kitehttp.exceptions.TokenException;
import com.zerodhatech.models.HistoricalData;
import org.json.JSONException;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.net.Proxy;
import java.util.Date;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/**
 * GuardedKiteConnect - the single shared KiteConnect used by the whole app,
 * with a guard on HISTORICAL CANDLE requests only.
 *
 * WHY: every strategy calls kiteConnect.getHistoricalData() on its own.
 * Zerodha allows about 3 historical requests per second for the whole
 * account. When the combined rate went over that, every request failed,
 * failed requests were never cached, so callers retried immediately -
 * a loop that blocked Momentum, Swing Retest and Rally for a whole day.
 *
 * WHAT THIS ADDS (historical requests only):
 *  1. Rate limit   - requests are spaced at least MIN_SPACING_MS apart
 *                    (2.5/second, below Zerodha's 3/second). Callers wait
 *                    their turn (normally well under a second) instead
 *                    of being rejected by Zerodha.
 *  2. Back-off     - after a failure for one instrument + interval, the
 *                    same request is not sent to Zerodha again for 15 s
 *                    (doubling up to 5 min while it keeps failing; reset
 *                    on the first success). The caller gets an exception
 *                    immediately - exactly what it already handles today
 *                    when Zerodha fails - so a retry loop cannot flood
 *                    Zerodha any more.
 *  3. Real reason  - the SDK's KiteException hides its text (getMessage()
 *                    is always null). The real Zerodha error, type and
 *                    HTTP code are logged here once per failure.
 *  4. Session/limit awareness - a TokenException (session expired)
 *                    pauses historical requests for 60 s; an HTTP 429
 *                    (too many requests) pauses them for 1 s.
 *
 * WHAT IS NOT CHANGED: every other KiteConnect method (orders, order
 * history, positions, quotes/LTP, margins, instruments, login) is
 * inherited untouched - same code, same timing. A successful historical
 * request returns the SAME HistoricalData object from the SDK, and a
 * failed one re-throws the SAME exception object (type preserved), so no
 * caller's logic changes.
 */
public class GuardedKiteConnect extends KiteConnect {

    private static final Logger log = LoggerFactory.getLogger(GuardedKiteConnect.class);

    static final long MIN_SPACING_MS = 400;        // 2.5 requests/second
    static final long MAX_QUEUE_WAIT_MS = 15_000;  // safety: never wait longer than this
    static final long BACKOFF_FIRST_MS = 15_000;
    static final long BACKOFF_MAX_MS = 300_000;
    static final long PAUSE_ON_TOKEN_ERROR_MS = 60_000;
    static final long PAUSE_ON_429_MS = 1_000;

    private final Object slotLock = new Object();
    private long nextSlotAt = 0;                   // guarded by slotLock
    private volatile long globalPauseUntil = 0;
    private volatile String globalPauseReason = null;

    private record Backoff(long until, long lengthMs, String reason) {}
    private final Map<String, Backoff> backoffs = new ConcurrentHashMap<>();

    public GuardedKiteConnect(String apiKey) {
        super(apiKey);
    }

    public GuardedKiteConnect(String apiKey, Proxy proxy, boolean enableDebugLog) {
        super(apiKey, proxy, enableDebugLog);
    }

    @Override
    public HistoricalData getHistoricalData(Date from, Date to, String token, String interval,
                                            boolean continuous, boolean oi)
            throws KiteException, IOException, JSONException {
        String key = token + "|" + interval;
        long now = now();

        // 1. Session problem or Zerodha told us to slow down: don't send anything yet.
        if (now < globalPauseUntil) {
            throw new SkippedRequestException("Historical requests paused for "
                    + secs(globalPauseUntil - now) + " s after: " + globalPauseReason);
        }
        // 2. This exact instrument + interval failed recently: don't resend yet.
        Backoff b = backoffs.get(key);
        if (b != null && now < b.until()) {
            throw new SkippedRequestException("Not re-sent to Zerodha for " + secs(b.until() - now)
                    + " s after an earlier failure: " + b.reason());
        }
        // 3. Take the next free slot (max 2.5 requests/second for the whole app).
        waitForSlot();

        try {
            HistoricalData data = callKite(from, to, token, interval, continuous, oi);
            backoffs.remove(key);                 // success clears the back-off
            return data;
        } catch (KiteException e) {
            onFailure(key, e.getClass().getSimpleName() + " (HTTP " + e.code + "): " + e.message, e);
            throw e;                               // same exception object, type preserved
        } catch (IOException | RuntimeException e) { // JSONException is a RuntimeException
            onFailure(key, e.getClass().getSimpleName() + ": " + e.getMessage(), null);
            throw e;
        }
    }

    /** The real SDK call. Separate method only so tests can replace it. */
    HistoricalData callKite(Date from, Date to, String token, String interval,
                            boolean continuous, boolean oi)
            throws KiteException, IOException, JSONException {
        return super.getHistoricalData(from, to, token, interval, continuous, oi);
    }

    private void waitForSlot() throws SkippedRequestException {
        long slot;
        synchronized (slotLock) {
            long now = now();
            slot = Math.max(now, nextSlotAt);
            if (slot - now > MAX_QUEUE_WAIT_MS) {
                throw new SkippedRequestException("Too many historical requests queued ("
                        + secs(slot - now) + " s wait) - not sent");
            }
            nextSlotAt = slot + MIN_SPACING_MS;
        }
        long wait = slot - now();
        if (wait > 0) sleep(wait);
    }

    private void onFailure(String key, String reason, KiteException e) {
        long now = now();
        Backoff prev = backoffs.get(key);
        long length = prev == null ? BACKOFF_FIRST_MS : Math.min(prev.lengthMs() * 2, BACKOFF_MAX_MS);
        backoffs.put(key, new Backoff(now + length, length, reason));

        if (e instanceof TokenException) {
            globalPauseUntil = now + PAUSE_ON_TOKEN_ERROR_MS;
            globalPauseReason = reason;
            log.error("[KITE-GUARD] Zerodha session problem on historical request {} - {}. " +
                            "ALL historical requests paused for {} s. Check the Kite login.",
                    key, reason, PAUSE_ON_TOKEN_ERROR_MS / 1000);
            return;
        }
        if (e != null && e.code == 429) {
            synchronized (slotLock) {
                nextSlotAt = Math.max(nextSlotAt, now + PAUSE_ON_429_MS);
            }
        }
        log.warn("[KITE-GUARD] Historical request {} failed - {}. Not re-sent for {} s.",
                key, reason, length / 1000);
    }

    long now() {
        return System.currentTimeMillis();
    }

    void sleep(long ms) {
        try {
            Thread.sleep(ms);
        } catch (InterruptedException ie) {
            Thread.currentThread().interrupt();
        }
    }

    private static long secs(long ms) {
        return Math.max(1, (ms + 999) / 1000);
    }

    /**
     * Thrown instead of sending a request that would only fail or flood
     * Zerodha. Callers already catch KiteException for every historical
     * call, so they handle it exactly like a Zerodha failure. Unlike the
     * SDK's own exceptions, getMessage() returns the reason.
     */
    public static class SkippedRequestException extends KiteException {
        public SkippedRequestException(String message) {
            super(message, 429);
        }

        @Override
        public String getMessage() {
            return message;
        }
    }
}