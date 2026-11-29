# AggregatePositions.java

Aggregation of 1M synthetic risk results with Java streams, written for the brief in `aggregate_positions.md`. It covers `groupingBy` collectors, top-N selection, a filtered breach map and a sequential vs parallel comparison.

**Run:** `java AggregatePositions.java` (JDK 21+, single-file launcher)

## Types and data

| Item | Purpose |
|---|---|
| `RiskResult(book, ric, scenarioId, delta, vega, pnl)` | One result row (record) |
| `generate()` | Builds 1,000,000 rows from a seeded `Random(42)`, so every run produces the same data |
| `limitFor(book)` | Per-book loss limit from 100k to 190k, based on the book number (not in the brief; added) |

Generated shape: 50 books, 2,000 RICs and 20 scenarios. `delta` is Gaussian with standard deviation 1,000, `vega` 200 and `pnl` 50,000.

## The four tasks

1. **Net delta per book:** `groupingBy(book, summingDouble(delta))`. The demo prints the first five books and the grand total.
2. **Top 10 exposures:** ranked by absolute pnl. It runs the brief's `sorted().limit(10)` and a bounded-heap version (`topNByAbsPnl`), times both, and checks they return the same rows.
3. **Breach map:** keeps rows where `pnl < -limitFor(book)`, then groups by scenario into a sorted `TreeMap<String, Set<String>>` of distinct books.
4. **Sequential vs parallel:** times three versions of task 1: sequential `groupingBy`, `parallelStream()` with `groupingBy`, and `parallelStream()` with `groupingByConcurrent`. It also compares the results with a tolerance.

## Decisions where the brief was open

- **"Top exposures" means absolute pnl.** The brief ranked by highest pnl, which shows only gains. Absolute value includes large losses.
- **Breach books are distinct.** The brief's `toList()` lists a book once per breaching row. A sorted set lists each book once.
- **Top 10 has a heap version.** Sorting 1M rows to keep 10 is O(n log n). A min-heap of size 10 is O(n log 10).
- **Tolerance for parallel sums.** Parallel streams add in a different order than sequential ones, so the demo compares with a tolerance rather than `==`.

## Sample output

From one run on a 16-core machine:

```
== 2. Top 10 exposures by |pnl| ==
  BOOK0   RIC1878  SCN5   pnl=  -240,087.96
  BOOK34  RIC8     SCN0   pnl=   236,745.63
  ...
  sorted+limit: 996 ms, bounded heap: 135 ms, same answer: true

== 3. Breaches: scenario -> books over limit (first 3 of 20) ==
  SCN0   30 books: [BOOK0, BOOK1, BOOK10, BOOK11, BOOK12, BOOK13]...

== 4. Net delta per book: sequential vs parallel ==
  cores: 16
  sequential groupingBy:              72.9 ms
  parallel groupingBy:                17.4 ms  (4.2x)
  parallel groupingByConcurrent:      32.6 ms  (2.2x)
  max |seq - parallel| = 5.821e-11, max |seq - concurrent| = 2.910e-11
```

Timings vary by machine and run. The data and the non-timing results are deterministic because of the fixed seed.

## Why parallel helped, but by less than the core count

Grouping is cheap per element, so the work is dominated by memory traffic over 1M record objects and by combining partial maps at the end. `parallel()` has each worker build its own `HashMap` and then merges them serially. With only 50 groups the merge is small, so parallel wins clearly, but a 4.2× gain on 16 cores falls well short of 16×. `groupingByConcurrent` skips the merge by sharing one `ConcurrentMap`, but 50 hot keys cause contention, so it was slower here than the plain parallel version. On small inputs or few cores, parallel can lose.

## Limitations

- The timing is a hand-rolled loop (3 warm-ups, median of 7), not JMH.
- The 1M `RiskResult` objects live on the heap, so memory use is significant and affects timings.
- `limitFor` and the data distributions are invented. Real data would change the breach counts and group sizes.
- `groupingByConcurrent` makes no ordering guarantees, which doesn't matter for a sum but would for other collectors.

See `approach-and-learning.md` for the reasoning behind these choices and what they teach.
