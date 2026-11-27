# PositionLookup.java

A position lookup and aggregation demo, written for the brief in `position-lookup.md`. It covers record map keys, a bounded LRU cache, concurrent aggregation and a `contains()` benchmark.

**Run:** `java PositionLookup.java` (JDK 21+, single-file launcher)

The file is self-contained. The Java 21 launcher can't see `EquityBook.java`, so the few types needed are nested inside `PositionLookup`.

## Types

| Type | Kind | Purpose |
|---|---|---|
| `PosKey(bookId, ric)` | record | Map key; generated `equals`/`hashCode` use both components |
| `Pos(key, quantity, price)` | record | Minimal position with `marketValue()` (stand-in for `Position` in `EquityBook.java`) |
| `LruCache<K,V>` | class | `LinkedHashMap` in access order; evicts the eldest entry past a configurable capacity |

## The four demos

`main` runs these in order. Each prints something you can check.

1. **`lookupDemo`:** stores one position under `PosKey("BOOK1","VOD.L")`, then finds it with a separately built equal key. An unknown key returns `null`.
2. **`lruDemo`:** a cache of capacity 3 is filled with `A`, `B`, `C`. Reading `A` makes `B` the least recently used, so adding `D` evicts `B`. The expected key order is `[C, A, D]`, least to most recently used.
3. **`aggregationDemo`:** 8 threads each make 200,000 `ConcurrentHashMap.merge(book, 1.0, Double::sum)` calls across 5 books. Each book must end at exactly 320,000, and the demo prints `OK` or `MISMATCH` per book.
4. **`benchmark`:** compares `ArrayList.contains` and `HashSet.contains` over 200,000 `PosKey`s. Half the probes are hits and half are misses, with a fixed random seed. It warms up first and prints a result sum so the JIT can't discard the lookups.

## Behavior worth knowing

- **LRU cache:** the `true` in `super(16, 0.75f, true)` selects access order, so `get()` refreshes an entry's recency. `removeEldestEntry` returns `size() > capacity`, which evicts one entry per insert once the cache is full.
- **Thread safety:** `LruCache` is not thread-safe. In access-order mode even `get()` modifies the map. For shared use, wrap it with `Collections.synchronizedMap`, as `lruDemo` does, or use a dedicated cache library such as Caffeine.
- **Aggregation:** `merge` is atomic per key, so there are no lost updates and no extra locking. The deltas are whole numbers, so double addition is exact and the check is deterministic. Fractional deltas would make the check flaky, because floating-point addition order varies between runs.
- **Benchmark:** `list.contains` is O(n) and a miss compares against all 200,000 elements. `set.contains` is O(1) on average.

## Sample output

```
== 2. LRU cache (capacity 3) ==
keys (LRU -> MRU): [C, A, D]
B evicted: true

== 3. Concurrent aggregation ==
  BOOK0  320,000  OK
  ...
  BOOK4  320,000  OK

== 4. contains(): ArrayList vs HashSet, 200k keys ==
  ArrayList.contains:    1,343,685 ns/op  (500 probes)
  HashSet.contains:             71 ns/op  (1,000,000 probes)
  HashSet is ~18,865x faster
```

The benchmark figures are from one run on the author's machine. Expect different numbers elsewhere, but a gap of several orders of magnitude.

## Limitations

- The benchmark is a hand-rolled timing loop. For rigorous numbers use JMH.
- The list gets 500 probes and the set 1,000,000, so the sample sizes differ. Each is reported per operation.
- `LruCache` has no statistics (hit rate, eviction count) and no thread-safe variant of its own.
- The cache and the position map aren't connected. The cache is exercised on its own, not as a revaluation cache for `Pos`.

See `approach-and-learning.md` for the reasoning behind these choices and what they teach.
