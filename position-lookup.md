# Position lookup + aggregation service. Starter outline:


// 1. Key type: record ensures correct equals/hashCode for free
record PosKey(String bookId, String ric) {}

Map<PosKey, Position> positions = new HashMap<>();

// 2. Bounded LRU cache of revaluation results (LinkedHashMap trick)
Map<PosKey, Double> cache = new LinkedHashMap<>(16, 0.75f, true) {
    protected boolean removeEldestEntry(Map.Entry<PosKey, Double> e) {
        return size() > 100_000;
    }
};

// 3. Concurrent aggregation skeleton (fill in with compute()/merge())
ConcurrentHashMap<String, Double> exposureByBook = new ConcurrentHashMap<>();
// exposureByBook.merge(book, delta, Double::sum);

// 4. Benchmark: contains() on ArrayList of 200k keys vs HashSet — measure and explain.
