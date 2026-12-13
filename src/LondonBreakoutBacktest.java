import java.io.IOException;
import java.nio.file.*;
import java.time.*;
import java.util.*;

/**
 * London Open Range Breakout backtest on hourly candles.
 *
 * Rules (all times Europe/London, so BST is handled):
 *  - Asian range = high/low of the 00:00-07:00 bars.
 *  - Skip the day if the range is wider than maxRangeMult x its 20-day average (if filter enabled).
 *  - Buy stop at rangeHigh + buffer, sell stop at rangeLow - buffer, active 07:00-12:00.
 *    First side to fill is the day's only trade (one trade per day).
 *  - Stop: opposite side of the range (or the range midpoint in "mid" mode).
 *  - Target: rr x risk. Anything still open is closed at the 16:00 bar's open.
 *  - Every trade pays costPips (spread + slippage).
 *
 * Hourly bars hide the order of events inside an hour, so ambiguity is resolved pessimistically:
 *  - stop and target touched in the same bar -> stop;
 *  - both entry levels touched in the same bar before any fill -> counted as a full loss.
 *
 * Usage: java src/LondonBreakoutBacktest.java data/eurusd_h1.csv [trades.csv]
 */
public class LondonBreakoutBacktest {
    static final ZoneId LONDON = ZoneId.of("Europe/London");
    static final double PIP = 0.0001;

    record Bar(ZonedDateTime t, double o, double h, double l, double c) {}
    record Trade(LocalDate date, int dir, double entry, double exit, double riskPips, double r, String how) {}
    record Config(String name, double rr, boolean midStop, boolean rangeFilter, double bufferPips,
                  double costPips, double maxRangeMult) {}

    public static void main(String[] args) throws IOException {
        Map<LocalDate, List<Bar>> days = load(Path.of(args[0]));
        System.out.printf("Data: %s  (%s to %s, %d trading days)%n%n", args[0],
                days.keySet().iterator().next(), ((TreeMap<LocalDate, List<Bar>>) days).lastKey(), days.size());

        List<Config> configs = List.of(
            new Config("Base: RR 1.5, full-range stop, filter", 1.5, false, true, 2, 1.0, 1.5),
            new Config("RR 1.0", 1.0, false, true, 2, 1.0, 1.5),
            new Config("RR 2.0", 2.0, false, true, 2, 1.0, 1.5),
            new Config("RR 1.5, mid-range stop", 1.5, true, true, 2, 1.0, 1.5),
            new Config("RR 2.0, mid-range stop", 2.0, true, true, 2, 1.0, 1.5),
            new Config("RR 1.5, no range filter", 1.5, false, false, 2, 1.0, 1.5),
            new Config("Base, zero costs (reference)", 1.5, false, true, 2, 0.0, 1.5)
        );

        System.out.printf("%-38s %6s %6s %8s %8s %7s %8s %9s %10s%n",
            "Variant", "Trades", "Win%", "AvgR", "TotalR", "PF", "MaxDD_R", "Pips", "1%risk");
        List<Trade> baseTrades = null;
        for (Config cfg : configs) {
            List<Trade> trades = run(days, cfg);
            if (baseTrades == null) baseTrades = trades;
            printSummary(cfg.name(), trades);
        }

        System.out.println("\nBase variant by year:");
        Map<Integer, List<Trade>> byYear = new TreeMap<>();
        for (Trade t : baseTrades) byYear.computeIfAbsent(t.date().getYear(), k -> new ArrayList<>()).add(t);
        for (var e : byYear.entrySet()) printSummary("  " + e.getKey(), e.getValue());

        Map<String, Integer> how = new TreeMap<>();
        for (Trade t : baseTrades) how.merge(t.how(), 1, Integer::sum);
        System.out.println("\nBase variant exit reasons: " + how);
        int maxLosing = 0, run = 0;
        for (Trade t : baseTrades) { run = t.r() < 0 ? run + 1 : 0; maxLosing = Math.max(maxLosing, run); }
        System.out.println("Base variant longest losing streak: " + maxLosing);
        double avgRisk = baseTrades.stream().mapToDouble(Trade::riskPips).average().orElse(0);
        System.out.printf("Base variant average stop distance: %.1f pips%n", avgRisk);

        if (args.length > 1) {
            List<String> lines = new ArrayList<>(List.of("date,dir,entry,exit,risk_pips,r,exit_reason"));
            for (Trade t : baseTrades)
                lines.add(String.format(Locale.ROOT, "%s,%s,%.5f,%.5f,%.1f,%.3f,%s", t.date(),
                    t.dir() > 0 ? "long" : "short", t.entry(), t.exit(), t.riskPips(), t.r(), t.how()));
            Files.write(Path.of(args[1]), lines);
            System.out.println("Trade log written to " + args[1]);
        }
    }

    static Map<LocalDate, List<Bar>> load(Path p) throws IOException {
        TreeMap<LocalDate, List<Bar>> days = new TreeMap<>();
        for (String line : Files.readAllLines(p)) {
            if (line.isBlank() || !Character.isDigit(line.charAt(0))) continue;
            String[] f = line.split(",");
            ZonedDateTime t = Instant.ofEpochSecond(Long.parseLong(f[0])).atZone(LONDON);
            if (t.getDayOfWeek() == DayOfWeek.SATURDAY || t.getDayOfWeek() == DayOfWeek.SUNDAY) continue;
            days.computeIfAbsent(t.toLocalDate(), k -> new ArrayList<>()).add(new Bar(t,
                Double.parseDouble(f[1]), Double.parseDouble(f[2]), Double.parseDouble(f[3]), Double.parseDouble(f[4])));
        }
        return days;
    }

    static List<Trade> run(Map<LocalDate, List<Bar>> days, Config cfg) {
        List<Trade> trades = new ArrayList<>();
        Deque<Double> recentRanges = new ArrayDeque<>();
        double buf = cfg.bufferPips() * PIP;

        for (var e : days.entrySet()) {
            List<Bar> bars = e.getValue();
            double hi = -1e9, lo = 1e9; int asian = 0;
            for (Bar b : bars) if (b.t().getHour() < 7) { hi = Math.max(hi, b.h()); lo = Math.min(lo, b.l()); asian++; }
            if (asian < 6) continue; // incomplete session (holiday / data gap)
            double range = hi - lo;

            double avg = recentRanges.stream().mapToDouble(d -> d).average().orElse(range);
            boolean full = recentRanges.size() >= 20;
            recentRanges.addLast(range);
            if (recentRanges.size() > 20) recentRanges.removeFirst();
            if (cfg.rangeFilter() && (!full || range > cfg.maxRangeMult() * avg)) continue;

            double longEntry = hi + buf, shortEntry = lo - buf;
            int dir = 0; double entry = 0, stop = 0, target = 0, risk = 0;
            Trade trade = null;

            for (Bar b : bars) {
                int hr = b.t().getHour();
                if (hr < 7) continue;
                if (dir == 0) {
                    if (hr >= 12) break; // no entry after noon
                    boolean upHit = b.h() >= longEntry, dnHit = b.l() <= shortEntry;
                    if (upHit && dnHit) { // whipsaw inside one hour: assume worst case
                        double r = cfg.midStop() ? (longEntry - (hi + lo) / 2) : (longEntry - shortEntry);
                        trade = new Trade(e.getKey(), 1, longEntry, longEntry - r, r / PIP,
                            -1 - cfg.costPips() / (r / PIP), "whipsaw");
                        break;
                    }
                    if (!upHit && !dnHit) continue;
                    dir = upHit ? 1 : -1;
                    double level = upHit ? longEntry : shortEntry;
                    entry = dir > 0 ? Math.max(level, b.o()) : Math.min(level, b.o()); // gap -> fill at open
                    stop = cfg.midStop() ? (hi + lo) / 2 : (dir > 0 ? shortEntry : longEntry);
                    risk = Math.abs(entry - stop);
                    target = entry + dir * cfg.rr() * risk;
                    // same bar as entry: pessimistic check
                    boolean stopHit = dir > 0 ? b.l() <= stop : b.h() >= stop;
                    boolean tgtHit = dir > 0 ? b.h() >= target : b.l() <= target;
                    if (stopHit) { trade = close(e.getKey(), dir, entry, stop, risk, cfg, "stop"); break; }
                    if (tgtHit) { trade = close(e.getKey(), dir, entry, target, risk, cfg, "target"); break; }
                    continue;
                }
                if (hr >= 16) { trade = close(e.getKey(), dir, entry, b.o(), risk, cfg, "time"); break; }
                boolean stopHit = dir > 0 ? b.l() <= stop : b.h() >= stop;
                boolean tgtHit = dir > 0 ? b.h() >= target : b.l() <= target;
                if (stopHit) { // gap through stop -> fill at open
                    double px = dir > 0 ? Math.min(stop, b.o()) : Math.max(stop, b.o());
                    trade = close(e.getKey(), dir, entry, px, risk, cfg, "stop"); break;
                }
                if (tgtHit) { trade = close(e.getKey(), dir, entry, target, risk, cfg, "target"); break; }
            }
            if (trade == null && dir != 0) { // data ended before 16:00
                Bar last = bars.get(bars.size() - 1);
                trade = close(e.getKey(), dir, entry, last.c(), risk, cfg, "time");
            }
            if (trade != null) trades.add(trade);
        }
        return trades;
    }

    static Trade close(LocalDate d, int dir, double entry, double exit, double risk, Config cfg, String how) {
        double pips = dir * (exit - entry) / PIP - cfg.costPips();
        return new Trade(d, dir, entry, exit, risk / PIP, pips / (risk / PIP), how);
    }

    static void printSummary(String name, List<Trade> trades) {
        int n = trades.size(), wins = 0;
        double total = 0, gp = 0, gl = 0, peak = 0, eq = 0, maxDd = 0, pips = 0, acct = 1.0;
        for (Trade t : trades) {
            if (t.r() > 0) { wins++; gp += t.r(); } else gl -= t.r();
            total += t.r(); eq += t.r(); peak = Math.max(peak, eq); maxDd = Math.max(maxDd, peak - eq);
            pips += t.r() * t.riskPips();
            acct *= 1 + 0.01 * t.r();
        }
        System.out.printf(Locale.ROOT, "%-38s %6d %5.1f%% %8.3f %8.1f %7.2f %8.1f %9.0f %+9.1f%%%n",
            name, n, n == 0 ? 0 : 100.0 * wins / n, n == 0 ? 0 : total / n, total,
            gl == 0 ? 0 : gp / gl, maxDd, pips, (acct - 1) * 100);
    }
}
