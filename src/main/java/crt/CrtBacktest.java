package crt;

import java.io.IOException;
import java.io.PrintWriter;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.DayOfWeek;
import java.time.LocalDate;
import java.time.temporal.TemporalAdjusters;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

/**
 * Backtest of the weekly Candle Range Theory (CRT) sweep-and-reject setup.
 *
 * <p>Rules (bearish; bullish is the mirror image):
 * <ol>
 *   <li>Candle 1 (C1) sets the range: CRT high = C1 high, CRT low = C1 low.</li>
 *   <li>Candle 2 (C2) trades above the CRT high but closes back inside the range.
 *       If C2 sweeps both sides it is ignored.</li>
 *   <li>Short at the open of candle 3 (C3). Stop = C2 high (the sweep extreme).
 *       Target = CRT low.</li>
 *   <li>Daily bars inside the trade decide which level is hit first. If the stop and
 *       the target are both inside one daily bar, the trade counts as a loss
 *       (conservative). Gaps through a level fill at the open.</li>
 * </ol>
 *
 * <p>Two holding modes are tested: exit at the close of C3 if neither level is hit
 * (the classic "one candle" CRT), or hold up to {@code MAX_WEEKS} weeks.
 *
 * <p>Usage: {@code java src/main/java/crt/CrtBacktest.java [daily.csv] [fromYear]}
 */
public class CrtBacktest {

    record Bar(LocalDate date, double open, double high, double low, double close) {}

    record Week(LocalDate monday, List<Bar> days, double open, double high, double low, double close) {}

    record Trade(LocalDate signalWeek, boolean isLong, double entry, double stop, double target,
                 LocalDate exitDate, double exit, String reason, double r) {}

    static final int MAX_WEEKS = 4;

    public static void main(String[] args) throws IOException {
        Path csv = Path.of(args.length > 0 ? args[0] : "data/dji_daily.csv");
        int fromYear = args.length > 1 ? Integer.parseInt(args[1]) : 1993;

        List<Bar> daily = load(csv);
        List<Week> weeks = toWeeks(daily);
        System.out.printf("Data: %s  %s -> %s  (%d daily bars, %d weeks)%n%n",
                csv.getFileName(), daily.get(0).date(), daily.get(daily.size() - 1).date(),
                daily.size(), weeks.size());

        for (int hold : new int[]{1, MAX_WEEKS}) {
            List<Trade> trades = run(weeks, hold, fromYear);
            String label = hold == 1 ? "Exit at close of candle 3 (classic CRT)"
                                     : "Hold until stop/target, max " + hold + " weeks";
            System.out.println("=== " + label + " ===");
            report("All trades", trades);
            report("Longs  (sweep of CRT low)", trades.stream().filter(Trade::isLong).toList());
            report("Shorts (sweep of CRT high)", trades.stream().filter(t -> !t.isLong()).toList());
            report("Since 2010", trades.stream().filter(t -> t.signalWeek().getYear() >= 2010).toList());
            report("Since 2020", trades.stream().filter(t -> t.signalWeek().getYear() >= 2020).toList());
            System.out.println();
            writeTrades(Path.of("results/trades_hold" + hold + "w.csv"), trades);
        }

        System.out.println("Last 5 trades (classic mode):");
        List<Trade> classic = run(weeks, 1, fromYear);
        classic.subList(Math.max(0, classic.size() - 5), classic.size())
               .forEach(CrtBacktest::printTrade);
        System.out.println("\nTrade lists written to results/");
    }

    // ---------------------------------------------------------------- strategy

    static List<Trade> run(List<Week> weeks, int maxWeeks, int fromYear) {
        List<Trade> trades = new ArrayList<>();
        int i = 2;
        while (i < weeks.size()) {
            Week c1 = weeks.get(i - 2), c2 = weeks.get(i - 1), c3 = weeks.get(i);
            boolean sweptHigh = c2.high() > c1.high();
            boolean sweptLow = c2.low() < c1.low();
            boolean closedInside = c2.close() < c1.high() && c2.close() > c1.low();
            if (c3.monday().getYear() < fromYear || !closedInside || sweptHigh == sweptLow) {
                i++;
                continue;
            }
            boolean isLong = sweptLow;
            double entry = c3.open();
            double stop = isLong ? c2.low() : c2.high();
            double target = isLong ? c1.high() : c1.low();
            // Skip if C3 gaps past the stop or the target before entry.
            if (isLong ? (entry <= stop || entry >= target) : (entry >= stop || entry <= target)) {
                i++;
                continue;
            }
            Trade t = simulate(weeks, i, maxWeeks, isLong, entry, stop, target, c2.monday());
            if (t == null) break;  // trade still open at end of data
            trades.add(t);
            // No overlapping trades: resume after the week the trade exited in.
            while (i < weeks.size() && !weeks.get(i).monday().isAfter(t.exitDate())) i++;
        }
        return trades;
    }

    static Trade simulate(List<Week> weeks, int start, int maxWeeks, boolean isLong,
                          double entry, double stop, double target, LocalDate signal) {
        double risk = Math.abs(entry - stop);
        int last = start + maxWeeks - 1;
        if (last >= weeks.size()) return null;
        for (int w = start; w <= last; w++) {
            for (Bar d : weeks.get(w).days()) {
                boolean hitStop = isLong ? d.low() <= stop : d.high() >= stop;
                boolean hitTarget = isLong ? d.high() >= target : d.low() <= target;
                if (hitStop) {
                    double fill = isLong ? Math.min(stop, d.open()) : Math.max(stop, d.open());
                    return trade(signal, isLong, entry, stop, target, d.date(), fill, "stop", risk);
                }
                if (hitTarget) {
                    double fill = isLong ? Math.max(target, d.open()) : Math.min(target, d.open());
                    return trade(signal, isLong, entry, stop, target, d.date(), fill, "target", risk);
                }
            }
        }
        Bar lastDay = weeks.get(last).days().get(weeks.get(last).days().size() - 1);
        return trade(signal, isLong, entry, stop, target, lastDay.date(), lastDay.close(), "time", risk);
    }

    static Trade trade(LocalDate signal, boolean isLong, double entry, double stop, double target,
                       LocalDate date, double exit, String reason, double risk) {
        double r = (isLong ? exit - entry : entry - exit) / risk;
        return new Trade(signal, isLong, entry, stop, target, date, exit, reason, r);
    }

    // ---------------------------------------------------------------- reporting

    static void report(String name, List<Trade> trades) {
        if (trades.isEmpty()) {
            System.out.printf("  %-28s no trades%n", name);
            return;
        }
        int n = trades.size();
        long wins = trades.stream().filter(t -> t.r() > 0).count();
        long targets = trades.stream().filter(t -> t.reason().equals("target")).count();
        long stops = trades.stream().filter(t -> t.reason().equals("stop")).count();
        double sumR = 0, grossWin = 0, grossLoss = 0, peak = 0, maxDd = 0, plannedRR = 0;
        double equity = 1.0;  // 1% risk per trade, compounded
        for (Trade t : trades) {
            sumR += t.r();
            if (t.r() > 0) grossWin += t.r(); else grossLoss -= t.r();
            peak = Math.max(peak, sumR);
            maxDd = Math.max(maxDd, peak - sumR);
            plannedRR += Math.abs(t.target() - t.entry()) / Math.abs(t.entry() - t.stop());
            equity *= 1 + 0.01 * t.r();
        }
        System.out.printf(Locale.US,
                "  %-28s n=%4d  win%%=%5.1f  target/stop/time=%d/%d/%d  avgR=%+.3f  totalR=%+7.1f"
                + "  PF=%.2f  maxDD=%.1fR  avg planned RR=%.2f  1%%-risk equity x%.2f%n",
                name, n, 100.0 * wins / n, targets, stops, n - targets - stops, sumR / n, sumR,
                grossLoss == 0 ? Double.POSITIVE_INFINITY : grossWin / grossLoss, maxDd,
                plannedRR / n, equity);
    }

    static void printTrade(Trade t) {
        System.out.printf(Locale.US, "  C2 week %s %-5s entry %9.2f stop %9.2f target %9.2f -> %s %9.2f on %s (%+.2fR)%n",
                t.signalWeek(), t.isLong() ? "LONG" : "SHORT", t.entry(), t.stop(), t.target(),
                t.reason(), t.exit(), t.exitDate(), t.r());
    }

    static void writeTrades(Path out, List<Trade> trades) throws IOException {
        Files.createDirectories(out.getParent());
        try (PrintWriter w = new PrintWriter(Files.newBufferedWriter(out))) {
            w.println("c2_week,side,entry,stop,target,exit_date,exit,reason,r");
            for (Trade t : trades) {
                w.printf(Locale.US, "%s,%s,%.2f,%.2f,%.2f,%s,%.2f,%s,%.4f%n", t.signalWeek(),
                        t.isLong() ? "long" : "short", t.entry(), t.stop(), t.target(),
                        t.exitDate(), t.exit(), t.reason(), t.r());
            }
        }
    }

    // ---------------------------------------------------------------- data

    static List<Bar> load(Path csv) throws IOException {
        List<Bar> bars = new ArrayList<>();
        for (String line : Files.readAllLines(csv).subList(1, Files.readAllLines(csv).size())) {
            String[] p = line.split(",");
            bars.add(new Bar(LocalDate.parse(p[0]), Double.parseDouble(p[1]), Double.parseDouble(p[2]),
                    Double.parseDouble(p[3]), Double.parseDouble(p[4])));
        }
        return bars;
    }

    static List<Week> toWeeks(List<Bar> daily) {
        List<Week> weeks = new ArrayList<>();
        List<Bar> cur = new ArrayList<>();
        LocalDate curMonday = null;
        for (Bar b : daily) {
            LocalDate monday = b.date().with(TemporalAdjusters.previousOrSame(DayOfWeek.MONDAY));
            if (curMonday != null && !monday.equals(curMonday)) {
                weeks.add(week(curMonday, cur));
                cur = new ArrayList<>();
            }
            curMonday = monday;
            cur.add(b);
        }
        if (!cur.isEmpty()) weeks.add(week(curMonday, cur));
        return weeks;
    }

    static Week week(LocalDate monday, List<Bar> days) {
        double hi = days.stream().mapToDouble(Bar::high).max().orElseThrow();
        double lo = days.stream().mapToDouble(Bar::low).min().orElseThrow();
        return new Week(monday, days, days.get(0).open(), hi, lo, days.get(days.size() - 1).close());
    }
}
