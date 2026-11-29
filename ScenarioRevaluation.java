import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Random;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.ThreadFactory;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.LongAdder;

// Run with: java ScenarioRevaluation.java   (JDK 21+)
// Revalue 10,000 positions under 100 scenarios in parallel, aggregate loss per scenario,
// and compare three fan-out strategies across several pool sizes.

public class ScenarioRevaluation {

    record Position(int id, double notional, double delta, double gamma, double vega) {}

    record Scenario(int id, double spotShock, double volShock) {}

    @FunctionalInterface
    interface Revaluer {
        double revalue(Position p, Scenario s);
    }

    /** What a strategy hands back: per-scenario loss, plus how the run went. */
    record Outcome(double[] lossByScenario, int failures, boolean timedOut, long millis) {}

    @FunctionalInterface
    interface Strategy {
        Outcome run(ExecutorService pool, List<Position> positions, List<Scenario> scenarios,
                    Revaluer revaluer, long timeoutSeconds) throws InterruptedException;
    }

    static final int POSITIONS = 10_000;
    static final int SCENARIOS = 100;
    static final int CHUNK = 500;          // positions per task in the batched strategy
    static final long TIMEOUT_SECONDS = 20 * 60;
    static final int RUNS = 3;             // timed runs per configuration; median is reported

    // ---------------------------------------------------------------- data + pricing

    /** Seeded, so every run revalues the same book. */
    static List<Position> generatePositions() {
        Random rnd = new Random(42);
        List<Position> out = new ArrayList<>(POSITIONS);
        for (int i = 0; i < POSITIONS; i++) {
            out.add(new Position(i,
                    rnd.nextGaussian() * 1_000_000,
                    rnd.nextGaussian(),
                    rnd.nextGaussian() * 0.01,
                    rnd.nextGaussian() * 500));
        }
        return out;
    }

    static List<Scenario> generateScenarios() {
        Random rnd = new Random(7);
        List<Scenario> out = new ArrayList<>(SCENARIOS);
        for (int i = 0; i < SCENARIOS; i++) {
            out.add(new Scenario(i, rnd.nextGaussian() * 0.05, rnd.nextGaussian() * 0.10));
        }
        return out;
    }

    /** Pure function of (position, scenario): taylor pnl plus a discounting ladder for some CPU cost. Returns loss (-pnl). */
    static double revalue(Position p, Scenario s) {
        double dS = p.notional() * s.spotShock();
        double pnl = p.delta() * dS + 0.5 * p.gamma() * dS * dS + p.vega() * s.volShock();
        double df = 0;
        for (int t = 1; t <= 8; t++) {
            df += Math.exp(-0.01 * t * (1 + s.spotShock()));
        }
        return -(pnl * df / 8);
    }

    // ---------------------------------------------------------------- helpers

    static ThreadFactory named(String pattern) {
        AtomicInteger n = new AtomicInteger();
        return r -> {
            Thread t = new Thread(r, String.format(pattern, n.getAndIncrement()));
            t.setDaemon(true);
            return t;
        };
    }

    /** Waits for all futures; on timeout cancels outstanding work. Never throws for task failures. */
    static boolean await(CompletableFuture<?> all, ExecutorService pool, long timeoutSeconds)
            throws InterruptedException {
        try {
            all.get(timeoutSeconds, TimeUnit.SECONDS);
            return false;
        } catch (TimeoutException e) {
            pool.shutdownNow();   // orTimeout alone would leave the tasks running
            return true;
        } catch (ExecutionException e) {
            throw new IllegalStateException("handled futures should not fail", e);
        }
    }

    static long ms(long t0) {
        return (System.nanoTime() - t0) / 1_000_000;
    }

    // ---------------------------------------------------------------- strategies

    /**
     * A: the starter outline, fixed. One future per (scenario, position) = 1M tasks, merged into a
     * ConcurrentHashMap as results arrive. Summation order depends on thread timing, so the doubles
     * can differ in the last bits from run to run.
     */
    static Outcome naive(ExecutorService pool, List<Position> positions, List<Scenario> scenarios,
                         Revaluer revaluer, long timeoutSeconds) throws InterruptedException {
        long t0 = System.nanoTime();
        ConcurrentHashMap<Integer, Double> loss = new ConcurrentHashMap<>();
        LongAdder failures = new LongAdder();

        List<CompletableFuture<Void>> futures = new ArrayList<>(positions.size() * scenarios.size());
        for (Scenario s : scenarios) {
            for (Position p : positions) {
                futures.add(CompletableFuture
                        .supplyAsync(() -> revaluer.revalue(p, s), pool)
                        .handle((v, ex) -> {                 // scenario is in scope here
                            if (ex != null) failures.increment();
                            else loss.merge(s.id(), v, Double::sum);
                            return null;
                        }));
            }
        }
        boolean timedOut = await(CompletableFuture.allOf(futures.toArray(CompletableFuture[]::new)), pool, timeoutSeconds);

        double[] out = new double[scenarios.size()];
        loss.forEach((id, v) -> out[id] = v);
        return new Outcome(out, (int) failures.sum(), timedOut, ms(t0));
    }

    /**
     * B: one task per (scenario, chunk of positions). Each task sums its chunk sequentially and writes
     * to its own slot; slots are reduced in fixed order afterwards, so the result is independent of
     * thread count and scheduling. No shared mutable state, so no contention.
     */
    static Outcome batched(ExecutorService pool, List<Position> positions, List<Scenario> scenarios,
                           Revaluer revaluer, long timeoutSeconds) throws InterruptedException {
        long t0 = System.nanoTime();
        int chunks = (positions.size() + CHUNK - 1) / CHUNK;
        double[][] partial = new double[scenarios.size()][chunks];
        LongAdder failures = new LongAdder();

        List<CompletableFuture<Void>> futures = new ArrayList<>(scenarios.size() * chunks);
        for (Scenario s : scenarios) {
            for (int c = 0; c < chunks; c++) {
                int from = c * CHUNK, to = Math.min(from + CHUNK, positions.size());
                int si = s.id(), ci = c;
                futures.add(CompletableFuture.runAsync(() -> {
                    double sum = 0;
                    for (int i = from; i < to; i++) sum += revaluer.revalue(positions.get(i), s);
                    partial[si][ci] = sum;
                }, pool).handle((v, ex) -> {
                    if (ex != null) failures.increment();   // failed chunk contributes 0, and is counted
                    return null;
                }));
            }
        }
        boolean timedOut = await(CompletableFuture.allOf(futures.toArray(CompletableFuture[]::new)), pool, timeoutSeconds);

        double[] out = new double[scenarios.size()];
        for (int s = 0; s < out.length; s++) {
            double sum = 0;
            for (int c = 0; c < chunks; c++) sum += partial[s][c];
            out[s] = sum;
        }
        return new Outcome(out, (int) failures.sum(), timedOut, ms(t0));
    }

    /**
     * C: one task per scenario (100 tasks). Each task owns its scenario's accumulator outright: no
     * merging at all. Coarsest grain, so it only keeps min(100, threads) cores busy and can suffer
     * load imbalance, but it has the least overhead.
     */
    static Outcome byScenario(ExecutorService pool, List<Position> positions, List<Scenario> scenarios,
                              Revaluer revaluer, long timeoutSeconds) throws InterruptedException {
        long t0 = System.nanoTime();
        double[] out = new double[scenarios.size()];
        LongAdder failures = new LongAdder();

        List<CompletableFuture<Void>> futures = new ArrayList<>(scenarios.size());
        for (Scenario s : scenarios) {
            futures.add(CompletableFuture.runAsync(() -> {
                double sum = 0;
                for (Position p : positions) sum += revaluer.revalue(p, s);
                out[s.id()] = sum;
            }, pool).handle((v, ex) -> {
                if (ex != null) failures.increment();
                return null;
            }));
        }
        boolean timedOut = await(CompletableFuture.allOf(futures.toArray(CompletableFuture[]::new)), pool, timeoutSeconds);
        return new Outcome(out, (int) failures.sum(), timedOut, ms(t0));
    }

    // ---------------------------------------------------------------- driver

    /** Single-threaded reference with the same order as strategy C. */
    static double[] sequential(List<Position> positions, List<Scenario> scenarios) {
        double[] out = new double[scenarios.size()];
        for (Scenario s : scenarios) {
            double sum = 0;
            for (Position p : positions) sum += revalue(p, s);
            out[s.id()] = sum;
        }
        return out;
    }

    static double maxAbsDiff(double[] a, double[] b) {
        double m = 0;
        for (int i = 0; i < a.length; i++) m = Math.max(m, Math.abs(a[i] - b[i]));
        return m;
    }

    static Outcome runOnce(Strategy strategy, int threads, List<Position> positions,
                           List<Scenario> scenarios, Revaluer revaluer) throws InterruptedException {
        ExecutorService pool = Executors.newFixedThreadPool(threads, named("reval-%d"));
        try {
            return strategy.run(pool, positions, scenarios, revaluer, TIMEOUT_SECONDS);
        } finally {
            pool.shutdownNow();
            pool.awaitTermination(10, TimeUnit.SECONDS);
        }
    }

    record Row(String strategy, int threads, long medianMs, double maxDiffVsSeq, boolean bitIdentical, int failures) {}

    public static void main(String[] args) throws InterruptedException {
        int cores = Runtime.getRuntime().availableProcessors();
        List<Position> positions = generatePositions();
        List<Scenario> scenarios = generateScenarios();
        System.out.printf("%,d positions x %d scenarios = %,d revaluations, %d cores%n%n",
                positions.size(), scenarios.size(), (long) positions.size() * scenarios.size(), cores);

        long t0 = System.nanoTime();
        double[] reference = sequential(positions, scenarios);
        System.out.printf("Sequential reference: %d ms, total loss %,.2f%n%n", ms(t0), sum(reference));

        Set<Integer> poolSizes = new LinkedHashSet<>(List.of(4, cores, cores * 2));
        String[] names = {"naive (1M tasks)", "batched (" + CHUNK + "/chunk)", "by-scenario (100)"};
        Strategy[] strategies = {ScenarioRevaluation::naive, ScenarioRevaluation::batched, ScenarioRevaluation::byScenario};

        // Warm up the JIT so the first configuration isn't penalised.
        runOnce(ScenarioRevaluation::batched, cores, positions, scenarios, ScenarioRevaluation::revalue);

        List<Row> rows = new ArrayList<>();
        for (int k = 0; k < strategies.length; k++) {
            for (int threads : poolSizes) {
                long[] times = new long[RUNS];
                Outcome last = null;
                boolean identical = true;
                for (int r = 0; r < RUNS; r++) {
                    Outcome o = runOnce(strategies[k], threads, positions, scenarios, ScenarioRevaluation::revalue);
                    times[r] = o.millis();
                    if (last != null) identical &= java.util.Arrays.equals(last.lossByScenario(), o.lossByScenario());
                    last = o;
                    if (o.timedOut()) throw new IllegalStateException(names[k] + " timed out");
                }
                java.util.Arrays.sort(times);
                rows.add(new Row(names[k], threads, times[RUNS / 2],
                        maxAbsDiff(last.lossByScenario(), reference), identical, last.failures()));
            }
        }
        printTable(rows);
        printPlot(rows);
        failureDemo(positions, scenarios, cores);
    }

    static void printTable(List<Row> rows) {
        System.out.printf("%-20s %7s %10s %14s %18s %9s%n",
                "strategy", "threads", "median ms", "max|diff| seq", "identical run2run", "failures");
        for (Row r : rows) {
            System.out.printf("%-20s %7d %10d %14.3e %18s %9d%n",
                    r.strategy(), r.threads(), r.medianMs(), r.maxDiffVsSeq(), r.bitIdentical(), r.failures());
        }
        System.out.println();
    }

    static void printPlot(List<Row> rows) {
        long max = rows.stream().mapToLong(Row::medianMs).max().orElse(1);
        System.out.println("Runtime (median ms):");
        for (Row r : rows) {
            int bar = (int) Math.max(1, 50 * r.medianMs() / max);
            System.out.printf("%-20s %3d thr |%s %d%n", r.strategy(), r.threads(), "#".repeat(bar), r.medianMs());
        }
        System.out.println();
    }

    /** Inject failures to show they're counted and don't abort the run. */
    static void failureDemo(List<Position> positions, List<Scenario> scenarios, int cores) throws InterruptedException {
        Revaluer flaky = (p, s) -> {
            if (p.id() == 123 && s.id() % 10 == 0) throw new IllegalStateException("bad market data");
            return revalue(p, s);
        };
        System.out.println("Failure demo (position 123 fails in scenarios 0,10,...,90 = 10 expected failures):");
        for (Object[] c : new Object[][]{{"naive", (Strategy) ScenarioRevaluation::naive},
                                         {"batched", (Strategy) ScenarioRevaluation::batched},
                                         {"by-scenario", (Strategy) ScenarioRevaluation::byScenario}}) {
            Outcome o = runOnce((Strategy) c[1], cores, positions, scenarios, flaky);
            System.out.printf("  %-12s failures=%d  completed=%s%n", c[0], o.failures(), !o.timedOut());
        }
        System.out.println("  (naive fails per revaluation; batched/by-scenario lose the whole chunk/scenario, so the");
        System.out.println("   counts are in tasks, not revaluations. Batched drops 1 chunk each; by-scenario drops 1 scenario each.)");
    }

    static double sum(double[] a) {
        double s = 0;
        for (double v : a) s += v;
        return s;
    }
}
