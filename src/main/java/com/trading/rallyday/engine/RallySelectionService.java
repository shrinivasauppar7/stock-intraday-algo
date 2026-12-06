package com.trading.rallyday.engine;

import com.trading.rallyday.config.RallyDayConfig;
import com.trading.rallyday.data.RallyFlowSampler;
import com.trading.rallyday.data.RallyMarketData;
import com.trading.rallyday.domain.RallyModels.Assessment;
import com.trading.rallyday.domain.RallyModels.Gate;
import com.trading.rallyday.domain.RallyModels.QuoteSnap;
import com.trading.rallyday.domain.RallyModels.Side;
import com.trading.sector.service.SectorStrengthService;
import com.trading.shared.risk.CrossStrategyPositionRegistry;
import com.trading.strategy.news.NewsIngestionService;
import com.trading.strategy.news.NewsItem;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;

import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalTime;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.ToIntFunction;

/**
 * RallySelectionService - from ~500 stocks to ONE LONG and ONE SHORT pick a day.
 *
 *  1. Pre-gates H1-H6 on every Nifty 500 stock (quotes + daily baselines only).
 *  2. Shortlist: survivors ranked by |% move| x relative volume, top N (30).
 *  3. Full assessment of the shortlist (all 13 hard gates + 9-part score).
 *  4. From pickStartTime: lock the best stock per side that passes ALL hard
 *     gates, scores >= minPickScore and leads #2 by >= minPickLead points.
 *     Before its first entry a pick is released if it stops passing the hard
 *     gates or its score drops below minPickScore; after an entry it stays
 *     the day's pick (continuations trade the same stock).
 *
 * Read-only use of the position registry, sector service and news service.
 */
@Service
public class RallySelectionService {

    private static final Logger log = LoggerFactory.getLogger(RallySelectionService.class);
    private static final ZoneId IST = ZoneId.of("Asia/Kolkata");

    public static final String STRATEGY = "RALLY_DAY";

    private final RallyDayConfig cfg;
    private final RallyMarketData data;
    private final RallyFlowSampler flow;
    private final CrossStrategyPositionRegistry registry;
    private final SectorStrengthService sectors;
    private final NewsIngestionService news;
    private final RallyAssessor assessor;

    /** A locked pick for the day. */
    public record Pick(String symbol, Side side, double score, Instant lockedAt, String reason) {}

    private final Map<Side, List<Assessment>> rankings = new ConcurrentHashMap<>();
    private final Map<Side, Pick> picks = new ConcurrentHashMap<>();
    private final Map<String, String> blacklist = new ConcurrentHashMap<>(); // symbol -> reason (e.g. MIS not allowed)
    private volatile Instant lastRunAt;
    private volatile int lastShortlistSize;
    private volatile LocalDate day = LocalDate.now(IST);

    public RallySelectionService(RallyDayConfig cfg, RallyMarketData data, RallyFlowSampler flow,
                                 CrossStrategyPositionRegistry registry, SectorStrengthService sectors,
                                 NewsIngestionService news) {
        this.cfg = cfg;
        this.data = data;
        this.flow = flow;
        this.registry = registry;
        this.sectors = sectors;
        this.news = news;
        this.assessor = new RallyAssessor(cfg);
        rankings.put(Side.LONG, List.of());
        rankings.put(Side.SHORT, List.of());
    }

    private synchronized void resetIfNewDay() {
        LocalDate today = LocalDate.now(IST);
        if (!today.equals(day)) {
            picks.clear();
            blacklist.clear();
            rankings.put(Side.LONG, List.of());
            rankings.put(Side.SHORT, List.of());
            lastRunAt = null;
            day = today;
        }
    }

    public void blacklist(String symbol, String reason) {
        blacklist.put(symbol, reason);
        log.warn("[RALLY-SELECT] {} excluded for today: {}", symbol, reason);
    }

    public Instant lastRunAt() { return lastRunAt; }
    public int lastShortlistSize() { return lastShortlistSize; }
    public Map<Side, Pick> picks() { resetIfNewDay(); return Map.copyOf(picks); }
    public List<Assessment> ranking(Side side) { resetIfNewDay(); return rankings.getOrDefault(side, List.of()); }

    /** Builds the assessment input for one symbol/side from current data. Null if no quote. */
    public RallyAssessor.Input input(String symbol, Side side) {
        QuoteSnap q = data.quote(symbol);
        if (q == null) return null;
        boolean isLong = side == Side.LONG;
        String holder = registry.getCurrentHoldings().get(symbol.toUpperCase());
        boolean heldElsewhere = holder != null && !STRATEGY.equals(holder);
        String bl = blacklist.get(symbol);
        boolean sectorOk;
        try { sectorOk = sectors.isSectorAlignedForSymbol(symbol, isLong); } catch (Exception e) { sectorOk = true; }
        String headline = null;
        try {
            LocalDate today = LocalDate.now(IST);
            for (NewsItem n : news.getItemsForSymbol(symbol)) {
                boolean fresh = n.publishedAt() != null && n.publishedAt().atZone(IST).toLocalDate().equals(today);
                boolean dirOk = n.sentiment() != null && (isLong
                        ? n.sentiment() == NewsItem.Sentiment.POSITIVE || n.sentiment() == NewsItem.Sentiment.STRONGLY_POSITIVE
                        : n.sentiment() == NewsItem.Sentiment.NEGATIVE || n.sentiment() == NewsItem.Sentiment.STRONGLY_NEGATIVE);
                if (fresh && dirOk) { headline = n.headline(); break; }
            }
        } catch (Exception ignored) { /* news is score-only */ }
        return new RallyAssessor.Input(symbol, side, q, data.baseline(symbol), data.today(symbol), data.series(symbol),
                data.niftyQuote(), flow.completedMinutes(symbol), flow.bookSamples(symbol),
                bl == null, bl == null ? "Nifty 500 stock" : bl,
                heldElsewhere, holder, sectorOk, headline != null, headline,
                LocalTime.now(IST), cfg.getMarketOpen());
    }

    /** Fresh full assessment of one symbol (used before every entry). */
    public Assessment reassess(String symbol, Side side) {
        RallyAssessor.Input in = input(symbol, side);
        return in == null ? null : assessor.assess(in);
    }

    /**
     * One selection run.
     * @param entriesToday number of entries already taken on a symbol today
     */
    public void run(ToIntFunction<String> entriesToday) {
        resetIfNewDay();
        List<RallyAssessor.Input> survivors = new ArrayList<>();
        for (String s : data.universe()) {
            QuoteSnap q = data.quote(s);
            if (q == null || q.prevClose() <= 0) continue;
            Side side = q.movePct() >= 0 ? Side.LONG : Side.SHORT;
            RallyAssessor.Input in = input(s, side);
            if (in == null) continue;
            if (assessor.preGates(in).stream().allMatch(Gate::pass)) survivors.add(in);
        }
        survivors.sort(Comparator.comparingDouble((RallyAssessor.Input in) ->
                Math.abs(in.quote().movePct()) * assessor.rvol(in)).reversed());
        List<String> shortlist = new ArrayList<>();
        for (RallyAssessor.Input in : survivors) {
            if (shortlist.size() >= cfg.getShortlistSize()) break;
            shortlist.add(in.symbol());
        }
        // Locked picks are always re-assessed, even if they fell off the shortlist.
        for (Pick p : picks.values()) if (!shortlist.contains(p.symbol())) shortlist.add(p.symbol());
        data.track(shortlist);
        flow.track(shortlist);
        lastShortlistSize = shortlist.size();

        List<Assessment> longs = new ArrayList<>(), shorts = new ArrayList<>();
        for (String s : shortlist) {
            QuoteSnap q = data.quote(s);
            if (q == null) continue;
            Pick locked = picks.values().stream().filter(p -> p.symbol().equals(s)).findFirst().orElse(null);
            Side side = locked != null ? locked.side() : (q.movePct() >= 0 ? Side.LONG : Side.SHORT);
            RallyAssessor.Input in = input(s, side);
            if (in == null) continue;
            Assessment a = assessor.assess(in);
            (side == Side.LONG ? longs : shorts).add(a);
        }
        Comparator<Assessment> order = Comparator.comparing((Assessment a) -> !a.allHardPass())
                .thenComparing(Comparator.comparingDouble(Assessment::score).reversed());
        longs.sort(order);
        shorts.sort(order);
        rankings.put(Side.LONG, List.copyOf(longs));
        rankings.put(Side.SHORT, List.copyOf(shorts));
        lastRunAt = Instant.now();

        if (!LocalTime.now(IST).isBefore(cfg.getPickStartTime())) {
            updatePick(Side.LONG, longs, entriesToday);
            updatePick(Side.SHORT, shorts, entriesToday);
        }
    }

    private void updatePick(Side side, List<Assessment> ranked, ToIntFunction<String> entriesToday) {
        Pick current = picks.get(side);
        if (current != null) {
            if (entriesToday.applyAsInt(current.symbol()) > 0) return;            // traded: stays the day's pick
            Assessment now = ranked.stream().filter(a -> a.symbol().equals(current.symbol())).findFirst().orElse(null);
            if (now != null && now.allHardPass() && now.score() >= cfg.getMinPickScore()) return; // still valid
            picks.remove(side);
            log.info("[RALLY-SELECT] {} pick {} released before any entry: {}", side, current.symbol(),
                    now == null ? "no longer assessed" : !now.allHardPass() ? "failed " + now.firstFailure()
                            : String.format("score %.1f < %.0f", now.score(), cfg.getMinPickScore()));
        }
        List<Assessment> passing = ranked.stream().filter(Assessment::allHardPass).toList();
        if (passing.isEmpty()) return;
        Assessment best = passing.get(0);
        double lead = passing.size() > 1 ? best.score() - passing.get(1).score() : Double.POSITIVE_INFINITY;
        if (best.score() < cfg.getMinPickScore() || lead < cfg.getMinPickLead()) return;
        if (blacklist.containsKey(best.symbol())) return;
        String reason = String.format("Score %.1f, lead %s, %+.2f%%, %.1fx volume", best.score(),
                Double.isInfinite(lead) ? "sole candidate" : String.format("%.1f", lead), best.movePct(), best.rvol());
        picks.put(side, new Pick(best.symbol(), side, best.score(), Instant.now(), reason));
        log.info("[RALLY-SELECT] {} PICK LOCKED: {} - {}", side, best.symbol(), reason);
    }

    /** Releases a pick that was blacklisted (e.g. the broker rejected MIS for it) so another can be chosen. */
    public void releasePick(Side side) { picks.remove(side); }

    /** Restart recovery: a side already traded today keeps the stock it traded as its pick. */
    public void restorePick(Side side, String symbol, double score) {
        resetIfNewDay();
        picks.put(side, new Pick(symbol, side, score, Instant.now(), "Restored after restart (traded today)"));
        log.info("[RALLY-SELECT] {} pick restored after restart: {}", side, symbol);
    }
}