import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Random;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;

// Run with: java PositionLookup.java   (JDK 21+)
// Self-contained: the single-file launcher can't see EquityBook.java, so the
// few types needed here are nested below.

public class PositionLookup {

    // 1. Key type: a record gives correct equals/hashCode for free.
    record PosKey(String bookId, String ric) {}

    record Pos(PosKey key, double quantity, double price) {
        double marketValue() { return quantity * price; }
    }

    // 2. Bounded LRU cache (LinkedHashMap with access order + removeEldestEntry).
    static final class LruCache<K, V> extends LinkedHashMap<K, V> {
        private final int capacity;

        LruCache(int capacity) {
            super(16, 0.75f, true); // true = iterate in access order, so get() refreshes recency
            this.capacity = capacity;
        }

        @Override
        protected boolean removeEldestEntry(Map.Entry<K, V> eldest) {
            return size() > capacity;
        }
    }

    public static void main(String[] args) throws Exception {
        lookupDemo();
        lruDemo();
        aggregationDemo();
        benchmark();
    }

    static void lookupDemo() {
        System.out.println("== 1. PosKey lookup ==");
        Map<PosKey, Pos> positions = new HashMap<>();
        PosKey k = new PosKey("BOOK1", "VOD.L");
        positions.put(k, new Pos(k, 10_000, 0.72));

        // A different instance with equal components finds the same entry.
        Pos found = positions.get(new PosKey("BOOK1", "VOD.L"));
        System.out.println("found  = " + found + "  mv=" + found.marketValue());
        System.out.println("absent = " + positions.get(new PosKey("BOOK2", "VOD.L")));
        System.out.println();
    }

    static void lruDemo() {
        System.out.println("== 2. LRU cache (capacity 3) ==");
        Map<PosKey, Double> cache = new LruCache<>(3);
        PosKey a = new PosKey("B", "A"), b = new PosKey("B", "B"),
               c = new PosKey("B", "C"), d = new PosKey("B", "D");
        cache.put(a, 1.0);
        cache.put(b, 2.0);
        cache.put(c, 3.0);
        cache.get(a);       // touch A, so B is now the least recently used
        cache.put(d, 4.0);  // over capacity: evicts B
        System.out.println("keys (LRU -> MRU): " + cache.keySet().stream().map(PosKey::ric).toList());
        System.out.println("B evicted: " + !cache.containsKey(b));

        // LinkedHashMap is not thread-safe, and in access-order mode even get() mutates it.
        // For shared use, wrap it (coarse lock) or use a purpose-built cache such as Caffeine.
        Map<PosKey, Double> shared = Collections.synchronizedMap(new LruCache<>(1_000));
        shared.put(a, 1.0);
        System.out.println();
    }

    // 3. Concurrent aggregation with ConcurrentHashMap.merge().
    static void aggregationDemo() throws Exception {
        System.out.println("== 3. Concurrent aggregation ==");
        int threads = 8, updatesPerThread = 200_000, books = 5;
        ConcurrentHashMap<String, Double> exposureByBook = new ConcurrentHashMap<>();

        ExecutorService pool = Executors.newFixedThreadPool(threads);
        for (int t = 0; t < threads; t++) {
            pool.submit(() -> {
                for (int i = 0; i < updatesPerThread; i++) {
                    // merge() is atomic per key: no lost updates, no external locking.
                    exposureByBook.merge("BOOK" + (i % books), 1.0, Double::sum);
                }
            });
        }
        pool.shutdown();
        if (!pool.awaitTermination(1, TimeUnit.MINUTES)) throw new IllegalStateException("timeout");

        // Deltas are whole numbers, so double addition is exact and the result is deterministic.
        double expectedPerBook = (double) threads * updatesPerThread / books;
        exposureByBook.entrySet().stream().sorted(Map.Entry.comparingByKey()).forEach(e ->
                System.out.printf("  %-6s %,.0f  %s%n", e.getKey(), e.getValue(),
                        e.getValue() == expectedPerBook ? "OK" : "MISMATCH (expected " + expectedPerBook + ")"));
        System.out.println();
    }

    // 4. ArrayList.contains (O(n) scan) vs HashSet.contains (O(1) average).
    static void benchmark() {
        System.out.println("== 4. contains(): ArrayList vs HashSet, 200k keys ==");
        int n = 200_000;
        List<PosKey> list = new ArrayList<>(n);
        for (int i = 0; i < n; i++) list.add(new PosKey("BOOK" + (i % 50), "RIC" + i));
        Set<PosKey> set = new HashSet<>(list);

        Random rnd = new Random(42);
        int listProbes = 500, setProbes = 1_000_000;
        // Half hits (random existing key), half misses; misses force a full scan of the list.
        PosKey[] probes = new PosKey[setProbes];
        for (int i = 0; i < setProbes; i++) {
            probes[i] = (i % 2 == 0)
                    ? list.get(rnd.nextInt(n))
                    : new PosKey("BOOK0", "MISSING" + i);
        }

        // Warm up so the JIT has compiled both paths before we time them.
        long sink = 0;
        for (int r = 0; r < 3; r++) {
            sink += run(list, null, probes, 100);
            sink += run(null, set, probes, 200_000);
        }

        long t0 = System.nanoTime();
        sink += run(list, null, probes, listProbes);
        double listNs = (System.nanoTime() - t0) / (double) listProbes;

        t0 = System.nanoTime();
        sink += run(null, set, probes, setProbes);
        double setNs = (System.nanoTime() - t0) / (double) setProbes;

        System.out.printf("  ArrayList.contains: %,12.0f ns/op  (%d probes)%n", listNs, listProbes);
        System.out.printf("  HashSet.contains:   %,12.0f ns/op  (%,d probes)%n", setNs, setProbes);
        System.out.printf("  HashSet is ~%,.0fx faster%n", listNs / setNs);
        System.out.println("  (sink=" + sink + ", printed so the JIT can't discard the lookups)");
        System.out.println("""

                Why: ArrayList.contains calls equals() on up to n elements, so a miss costs O(n)
                (200k record comparisons). HashSet hashes the key to a bucket and compares only
                the few entries there: O(1) on average. The record's generated hashCode/equals
                is what makes PosKey safe as a hash key. Caveat: this is a hand-rolled timing
                loop; for rigorous numbers use JMH.""");
    }

    private static long run(List<PosKey> list, Set<PosKey> set, PosKey[] probes, int count) {
        long hits = 0;
        for (int i = 0; i < count; i++) {
            PosKey p = probes[i];
            if (list != null ? list.contains(p) : set.contains(p)) hits++;
        }
        return hits;
    }
}
