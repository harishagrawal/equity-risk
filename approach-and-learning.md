# Approach and Learning

Notes on the four exercises in this folder and what each one teaches.

| Exercise | Brief | Solution | Doc | Run with |
|---|---|---|---|---|
| Equity-book domain model | `equity-book-domain.md` | `EquityBook.java` | `EquityBook.md` | `java EquityBook.java` |
| Position lookup + aggregation | `position-lookup.md` | `PositionLookup.java` | `PositionLookup.md` | `java PositionLookup.java` |
| Aggregate 1M positions | `aggregate_positions.md` | `AggregatePositions.java` | `AggregatePositions.md` | `java AggregatePositions.java` |
| Parallel scenario revaluation | `scenario-revaluation-task.md` | `ScenarioRevaluation.java` | `scenario-revaluation.md` | `java ScenarioRevaluation.java` |

All four need JDK 21 or later. They were run on JDK 21.0.2.

---

## 1. Equity-book domain model (`EquityBook.java`)

### Approach

The brief was a skeleton with gaps. I filled the gaps and invented the types it referenced but never defined (`ScenarioType`, `Shock`).

- **Sealed hierarchy:** `Instrument` is a `sealed interface` that permits only `Equity` and `IndexFuture`. Both are records.
- **Validation in compact constructors:** records reject nulls up front. `Position.of(...)` also rejects a blank book and a negative price.
- **Builder:** `Scenario.Builder` is mutable and fluent. `build()` checks required fields and returns an immutable `Scenario` record whose shock list is copied with `List.copyOf`.
- **Exhaustive switch:** `describe(Instrument)` switches over the sealed type with no `default`.
- **try-with-resources:** a `ReportSession` collects per-book reports and prints them when it closes.

### What it teaches

- **Sealed types and exhaustive switches work together.** Because the compiler knows every permitted subtype, a `switch` with no `default` is checked for completeness. Adding a third `Instrument` makes every such switch fail to compile until it is handled. A `default` branch would silently hide that.
- **Records suit value types.** `equals`, `hashCode`, `toString` and immutability come for free. The compact constructor is the right place for invariants, so an invalid object can never exist.
- **Builders turn mutable construction into an immutable result.** The defensive copy in the `Scenario` constructor matters. Without it, the builder could keep mutating the list inside an "immutable" record.
- **try-with-resources closes in reverse order.** The first version opened two `BookReport` resources, and they printed in reverse order of opening. This is correct behavior, not a bug. The fix was to change the design: one `ReportSession` resource owns several reports and prints them in the order they were opened. When ordering matters, put it in one resource.
- **Source-launcher quirk.** `java File.java` runs the *first* class in the file. My first attempt put an enum first and failed with "can't find main(String[]) method in class: AssetClass". Putting the `public class` first fixed it. `javac` doesn't care about the order.

---

## 2. Position lookup + aggregation (`PositionLookup.java`)

### Approach

Four independent demos, one per part of the brief, each printing something checkable.

1. **`PosKey` record as a map key**, looked up with a freshly built, equal key.
2. **Bounded LRU cache** as a reusable `LruCache<K,V>` (a `LinkedHashMap` in access order with `removeEldestEntry`). The demo uses capacity 3 so eviction is visible.
3. **Concurrent aggregation:** 8 threads call `ConcurrentHashMap.merge(...)` 200k times each, then the totals are checked against the expected value.
4. **Benchmark:** `ArrayList.contains` against `HashSet.contains` over 200k keys, with warm-up and a mix of hits and misses.

The file is self-contained. The single-file launcher in Java 21 can't see other source files, so the few types it needs are nested instead of reused from `EquityBook.java`.

### What it teaches

- **Records make correct hash keys.** The generated `equals` and `hashCode` use every component, so two separately built `PosKey("BOOK1","VOD.L")` values find the same entry.
- **The LRU trick relies on two details.** The `true` argument in `LinkedHashMap(16, 0.75f, true)` switches to access order, so `get()` refreshes recency. `removeEldestEntry` then evicts the least recently used entry once the size passes the cap. In the demo, touching `A` before adding `D` meant `B` was evicted rather than `A`.
- **That LRU cache is not thread-safe.** In access-order mode even `get()` modifies the structure. For shared use, wrap it with `Collections.synchronizedMap` (a coarse lock), or use a purpose-built cache such as Caffeine.
- **`ConcurrentHashMap.merge` is atomic per key.** It gave no lost updates and needed no external locking. A plain `HashMap` with `get` then `put` would race.
- **Verify concurrency results, and keep the test deterministic.** The deltas are whole numbers, so double addition is exact and every book must end at exactly 320,000. With fractional deltas, floating-point addition order would make the check flaky even when the code is correct.
- **Algorithmic complexity is visible in practice.** On this machine `ArrayList.contains` took about 1.34 ms per lookup and `HashSet.contains` about 71 ns, roughly 19,000× faster. A list miss compares against all 200k elements (O(n)). A hash lookup goes to one bucket (O(1) on average).
- **Benchmarking by hand needs care.** The benchmark warms up so the JIT has compiled both paths. It mixes hits and misses, and it prints a result sum so the JIT can't discard the lookups as dead code. Even so, treat the numbers as indicative and use JMH for anything rigorous.

---

## 3. Aggregate 1M positions (`AggregatePositions.java`)

### Approach

The brief gave one record and four stream pipelines to complete. I generated 1,000,000 rows from a seeded `Random(42)` (50 books, 2,000 RICs, 20 scenarios), so every run sees the same data, then implemented each pipeline.

1. **Net delta per book:** `groupingBy(book, summingDouble(delta))`.
2. **Top 10 exposures:** the brief's `sorted().limit(10)`, plus a bounded-heap version, timed against each other and checked for the same answer.
3. **Breach map:** filter on `pnl < -limitFor(book)`, then group by scenario into a sorted map of distinct books. I wrote `limitFor`, which the brief left undefined.
4. **Sequential vs parallel:** the same grouping with `groupingBy`, `parallelStream()` and `groupingByConcurrent`, using 3 warm-up runs and the median of 7 timed runs.

Three places where the brief was open or off, and what I chose:
- **"Top exposures" is absolute pnl.** The brief ranked by highest pnl, which only shows gains.
- **Breach books are distinct.** `toList()` would list a book once per breaching row, so I collected into a sorted set.
- **Parallel results are compared with a tolerance,** not `==`.

### What it teaches

- **Sorting everything to keep ten is wasteful.** On this machine `sorted().limit(10)` over 1M rows took 996 ms. A min-heap of size 10 gave the identical answer in 135 ms, because it is O(n log 10) rather than O(n log n).
- **Read the brief's ranking criterion critically.** "Top exposures" and "highest pnl" are different questions. Ask what the number is used for before choosing the comparator.
- **Pick the collector that matches the question.** `mapping(..., toList())` and `mapping(..., toCollection(TreeSet::new))` give different answers to "which books breached", and the second is usually the one wanted.
- **Parallel streams help, but by less than the core count.** On 16 cores, `parallel()` took 17.4 ms against 72.9 ms sequential, a 4.2× speedup. Each worker builds its own map, and the merge step is serial.
- **`groupingByConcurrent` is not automatically faster.** It skips the merge but shares one map, and 50 hot keys cause contention, so it took 32.6 ms, slower than plain parallel `groupingBy`.
- **Floating-point sums depend on order.** The parallel and sequential totals differed by about 6e-11. That's noise, not a bug, so compare with a tolerance. This is the same lesson as the whole-number deltas in `PositionLookup.java`, seen from the other side.
- **Timing needs a method.** Warm-up runs, several measured runs and the median reduce JIT and noise effects, but a hand-rolled loop still isn't JMH.

---

## 4. Parallel scenario revaluation (`ScenarioRevaluation.java`)

### Approach

The brief was a starter outline: revalue 10,000 positions under 100 scenarios (1M revaluations) on a thread pool and aggregate loss per scenario. I fixed its bugs, then implemented the three fan-out strategies it proposed and compared them on pools of 4, `cores` and `cores*2` threads (median of 3 runs, plus a single-threaded reference).

1. **Naive:** one `CompletableFuture` per (scenario, position), merged into a `ConcurrentHashMap` as results arrive.
2. **Batched:** one task per (scenario, 500-position chunk). Each task writes its own slot and the slots are summed in fixed order.
3. **By-scenario:** one task per scenario, so each task owns its accumulator.

Fixes to the outline: the out-of-scope `scenario` in the `thenAccept` lambda, `allOf` failing fast (failures are now handled per future and counted), `orTimeout` not cancelling work (now `get(timeout)` plus `shutdownNow()`), the undefined `named(..)`, and the missing pool shutdown.

### What it teaches

- **Task granularity dominates when the work is tiny.** On 16 cores, the naive version took about 1 s against 95 ms sequential. It is about 10x slower than not parallelising, because future allocation and `merge` contention cost more than the roughly 100 ns of work per task. Batched took about 14 ms and by-scenario about 10 ms.
- **Parallelism only pays when each task does enough work.** With this cheap pricer the parallel versions are only a few times faster than sequential at best. A real pricer should show a much bigger gain.
- **Fixed-order reduction makes parallel sums deterministic.** Naive gave different bits from run to run. Batched and by-scenario gave identical results at every thread count. This is the third appearance of the floating-point ordering lesson, after `PositionLookup.java` and `AggregatePositions.java`.
- **Coarser tasks trade flexibility for speed.** By-scenario is fastest here but can use at most 100 threads and suffers if scenarios cost different amounts. Batched is nearly as fast and scales with the chunk count.
- **`orTimeout` doesn't stop the work.** It only completes the future exceptionally, so a timeout has to cancel the pool explicitly.
- **Failure granularity follows task granularity.** Naive loses one revaluation per failure, batched loses a chunk, by-scenario loses a scenario. Failures are counted but not retried, so a scenario with failures has a partial total.
- **File naming trap.** On a case-insensitive filesystem, `TaskAggregator.md` and `taskAggregator.md` are the same file, and writing one overwrote the other. Avoid names that differ only by case.

---

## Cross-cutting takeaways

- Encode constraints in types (sealed, records, immutability) and let the compiler enforce them.
- Validate at construction, so the rest of the code can trust its inputs.
- Choose data structures by access pattern: a hash for lookup, a scan for none, an ordered map for recency, a bounded heap for top-N.
- Test concurrent code against an independently computed expected answer.
- Floating-point results depend on summation order: use whole numbers for exact checks, or tolerances for parallel sums.
- Measure before assuming parallelism helps, and expect less than a linear speedup. With very cheap tasks it can be slower than sequential, so size tasks to the work.
- For deterministic parallel results, give each task its own output slot and reduce in a fixed order.
- When a result surprises you (reverse close order, the launcher error), find the underlying rule rather than patching the symptom.
