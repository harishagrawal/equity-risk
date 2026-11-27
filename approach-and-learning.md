# Approach and Learning

Notes on the two exercises in this folder and what each one teaches.

| Exercise | Brief | Solution | Run with |
|---|---|---|---|
| Equity-book domain model | `equity-book-domain.md` | `EquityBook.java` | `java EquityBook.java` |
| Position lookup + aggregation | `position-lookup.md` | `PositionLookup.java` | `java PositionLookup.java` |

Both need JDK 21 or later. They were run on JDK 21.0.2.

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

## Cross-cutting takeaways

- Encode constraints in types (sealed, records, immutability) and let the compiler enforce them.
- Validate at construction, so the rest of the code can trust its inputs.
- Choose data structures by access pattern: a hash for lookup, a scan for none, an ordered map for recency.
- Test concurrent code against an independently computed expected answer.
- When a result surprises you (reverse close order, the launcher error), find the underlying rule rather than patching the symptom.
