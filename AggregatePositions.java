import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.PriorityQueue;
import java.util.Random;
import java.util.Set;
import java.util.TreeMap;
import java.util.TreeSet;
import java.util.concurrent.ConcurrentMap;
import java.util.function.Supplier;
import java.util.stream.Collectors;

// Run with: java AggregatePositions.java   (JDK 21+)

public class AggregatePositions {

    record RiskResult(String book, String ric, String scenarioId, double delta, double vega, double pnl) {}

    static final int ROWS = 1_000_000;
    static final int BOOKS = 50;
    static final int RICS = 2_000;
    static final int SCENARIOS = 20;

    /** Per-book loss limit: 100k to 190k depending on the book number. */
    static double limitFor(String book) {
        int idx = Integer.parseInt(book.substring("BOOK".length()));
        return 100_000 + 10_000.0 * (idx % 10);
    }

    /** Seeded, so every run produces the same 1M rows. */
    static List<RiskResult> generate() {
        Random rnd = new Random(42);
        List<RiskResult> out = new ArrayList<>(ROWS);
        for (int i = 0; i < ROWS; i++) {
            out.add(new RiskResult(
                    "BOOK" + rnd.nextInt(BOOKS),
                    "RIC" + rnd.nextInt(RICS),
                    "SCN" + rnd.nextInt(SCENARIOS),
                    rnd.nextGaussian() * 1_000,
                    rnd.nextGaussian() * 200,
                    rnd.nextGaussian() * 50_000));
        }
        return out;
    }

    public static void main(String[] args) {
        long t0 = System.nanoTime();
        List<RiskResult> results = generate();
        System.out.printf("Generated %,d rows in %.0f ms (%d books, %d RICs, %d scenarios)%n%n",
                results.size(), ms(t0), BOOKS, RICS, SCENARIOS);

        // 1. Net delta per book
        Map<String, Double> deltaByBook = netDelta(results);
        System.out.println("== 1. Net delta per book (first 5 of " + deltaByBook.size() + ") ==");
        new TreeMap<>(deltaByBook).entrySet().stream().limit(5)
                .forEach(e -> System.out.printf("  %-7s %,15.2f%n", e.getKey(), e.getValue()));
        System.out.printf("  total   %,15.2f%n%n", deltaByBook.values().stream().mapToDouble(Double::doubleValue).sum());

        // 2. Top 10 exposures, ranked by absolute pnl (largest gains and losses alike)
        Comparator<RiskResult> byAbsPnl = Comparator.comparingDouble((RiskResult r) -> Math.abs(r.pnl())).reversed();
        long t = System.nanoTime();
        List<RiskResult> top10 = results.stream().sorted(byAbsPnl).limit(10).toList();
        double sortMs = ms(t);
        t = System.nanoTime();
        List<RiskResult> top10Heap = topNByAbsPnl(results, 10);
        double heapMs = ms(t);
        System.out.println("== 2. Top 10 exposures by |pnl| ==");
        top10.forEach(r -> System.out.printf("  %-7s %-8s %-6s pnl=%,13.2f%n", r.book(), r.ric(), r.scenarioId(), r.pnl()));
        System.out.printf("  sorted+limit: %.0f ms, bounded heap: %.0f ms, same answer: %s%n%n",
                sortMs, heapMs, top10.equals(top10Heap));

        // 3. Breach map: scenarioId -> distinct books with a loss beyond their limit
        Map<String, Set<String>> breaches = results.stream()
                .filter(r -> r.pnl() < -limitFor(r.book()))
                .collect(Collectors.groupingBy(RiskResult::scenarioId, TreeMap::new,
                        Collectors.mapping(RiskResult::book, Collectors.toCollection(TreeSet::new))));
        System.out.println("== 3. Breaches: scenario -> books over limit (first 3 of " + breaches.size() + ") ==");
        breaches.entrySet().stream().limit(3).forEach(e -> System.out.printf(
                "  %-6s %2d books: %s%n", e.getKey(), e.getValue().size(), e.getValue().stream().limit(6).toList() + "..."));
        System.out.println();

        // 4. Sequential vs parallel
        parallelComparison(results, deltaByBook);
    }

    static Map<String, Double> netDelta(List<RiskResult> results) {
        return results.stream().collect(Collectors.groupingBy(RiskResult::book,
                Collectors.summingDouble(RiskResult::delta)));
    }

    /** O(n log k) instead of sorting all n rows: keep a min-heap of the k largest so far. */
    static List<RiskResult> topNByAbsPnl(List<RiskResult> rows, int n) {
        Comparator<RiskResult> byAbsPnl = Comparator.comparingDouble((RiskResult r) -> Math.abs(r.pnl()));
        PriorityQueue<RiskResult> heap = new PriorityQueue<>(n + 1, byAbsPnl);
        for (RiskResult r : rows) {
            heap.add(r);
            if (heap.size() > n) heap.poll(); // drop the smallest
        }
        List<RiskResult> out = new ArrayList<>(heap);
        out.sort(byAbsPnl.reversed());
        return out;
    }

    static void parallelComparison(List<RiskResult> results, Map<String, Double> seq) {
        System.out.println("== 4. Net delta per book: sequential vs parallel ==");
        System.out.println("  cores: " + Runtime.getRuntime().availableProcessors());

        Supplier<Object> sequential = () -> netDelta(results);
        Supplier<Object> parallel = () -> results.parallelStream().collect(Collectors.groupingBy(
                RiskResult::book, Collectors.summingDouble(RiskResult::delta)));
        Supplier<Object> concurrent = () -> results.parallelStream().collect(Collectors.groupingByConcurrent(
                RiskResult::book, Collectors.summingDouble(RiskResult::delta)));

        double seqMs = medianMs(sequential), parMs = medianMs(parallel), conMs = medianMs(concurrent);
        System.out.printf("  sequential groupingBy:            %6.1f ms%n", seqMs);
        System.out.printf("  parallel groupingBy:              %6.1f ms  (%.1fx)%n", parMs, seqMs / parMs);
        System.out.printf("  parallel groupingByConcurrent:    %6.1f ms  (%.1fx)%n", conMs, seqMs / conMs);

        // Parallel sums add in a different order, so compare with a tolerance, not equality.
        @SuppressWarnings("unchecked")
        Map<String, Double> par = (Map<String, Double>) parallel.get();
        @SuppressWarnings("unchecked")
        ConcurrentMap<String, Double> con = (ConcurrentMap<String, Double>) concurrent.get();
        System.out.printf("  max |seq - parallel| = %.3e, max |seq - concurrent| = %.3e%n",
                maxDiff(seq, par), maxDiff(seq, con));
        System.out.println("""

                Why: grouping is cheap per element, so the work is dominated by memory traffic
                over 1M record objects and by combining partial HashMaps at the end. The parallel
                stream splits the list across the common ForkJoinPool, and each worker builds its
                own map; the merge step is serial and adds overhead. With 50 groups that merge is
                small, so parallel usually wins on a multi-core machine, but by well under the core
                count. groupingByConcurrent skips the merge by sharing one ConcurrentMap, at the
                cost of contention on 50 hot keys. On small inputs or few cores, parallel can be
                slower. Always measure; this is a simple timing loop, not JMH.""");
    }

    /** Warm up, then the median of several timed runs. */
    static double medianMs(Supplier<Object> task) {
        Object sink = null;
        for (int i = 0; i < 3; i++) sink = task.get();
        double[] times = new double[7];
        for (int i = 0; i < times.length; i++) {
            long t = System.nanoTime();
            sink = task.get();
            times[i] = ms(t);
        }
        if (sink == null) throw new AssertionError(); // keeps the results observable to the JIT
        Arrays.sort(times);
        return times[times.length / 2];
    }

    static double maxDiff(Map<String, Double> a, Map<String, Double> b) {
        double max = 0;
        for (var e : a.entrySet()) max = Math.max(max, Math.abs(e.getValue() - b.get(e.getKey())));
        return max;
    }

    static double ms(long startNanos) { return (System.nanoTime() - startNanos) / 1e6; }
}
