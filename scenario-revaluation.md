# ScenarioRevaluation

Revalue 10,000 positions under 100 scenarios (1M revaluations) in parallel and aggregate the loss per scenario safely.
Implementation: `ScenarioRevaluation.java`. Run with `java ScenarioRevaluation.java` (JDK 21+). The task brief is in `scenario-revaluation-task.md`.

## What it does

- `revalue(Position, Scenario)` is a pure function that returns a loss (`-pnl`). It uses a Taylor pnl (delta, gamma, vega) and a small discounting ladder.
- Data is seeded, so each run revalues the same book.
- Three fan-out strategies produce `double[] lossByScenario`. Each runs on a fresh fixed pool of 4, `cores` and `cores*2` threads.
- Each configuration runs 3 times, and the median is reported.
- A single-threaded reference is computed, and every strategy is compared against it.
- A failure demo injects an exception for one position across 10 scenarios.

## Strategies

| | Tasks | Aggregation | Deterministic? |
|---|---|---|---|
| **naive** | 1M, one per (scenario, position) | `ConcurrentHashMap.merge(.., Double::sum)` as results arrive | No. Summation order follows thread timing. |
| **batched** | 2,000, one per (scenario, 500-position chunk) | Each task writes its own slot, then slots are summed in fixed order | Yes |
| **by-scenario** | 100, one per scenario | Task owns its scenario's accumulator, no merging | Yes |

## Fixes to the starter outline

1. **`scenario` was out of scope** in the `thenAccept` lambda. The merge is now done in a `handle` created alongside the future, where the scenario is known.
2. **`allOf` fails fast.** Each future goes through `handle`, so failures are counted rather than thrown and the run completes.
3. **`orTimeout` doesn't cancel work.** `await` uses `get(timeout)` and, on timeout, calls `pool.shutdownNow()`.
4. **`named(..)` is implemented** as a thread factory, with daemon threads.
5. **Pools are always shut down** in `runOnce`.
6. **Memory.** Naive still holds 1M futures, which is the cost of the design. Batched holds 2,000.

## Results (16 cores, one run on a laptop)

| strategy | threads | median ms | identical run-to-run |
|---|---|---|---|
| naive | 4 / 16 / 32 | 1018 / 981 / 626 | **false** |
| batched | 4 / 16 / 32 | 23 / 14 / 16 | true |
| by-scenario | 4 / 16 / 32 | 20 / 10 / 11 | true |

The sequential reference is **95 ms**. All strategies agree with it to within about 1e-5 on totals of about 1e9 each, which is rounding noise.

## Learnings

- **Task granularity dominates.** Revaluation is about 100 ns of work, so with 1M tasks the cost is future allocation, queueing and `merge` contention. Naive is about 10x *slower than sequential*. Batching removes that overhead.
- **Pool size matters only when there is enough work per task.** Naive improves at 32 threads, probably because more threads hide queue contention rather than because it computes faster. Batched and by-scenario barely move beyond 16.
- **By-scenario is fastest here but least flexible.** It has only 100 tasks, so it can use at most 100 threads, and it suffers if scenarios have uneven cost. Batched is nearly as fast and scales with the number of chunks. It is the safer default if the pricing cost grows.
- **Floating-point addition isn't associative.** Naive gives slightly different bits on each run. Fixed-order reduction (batched, by-scenario) gives bit-identical results regardless of thread count, which matters for auditability and regression tests.
- **Parallelism only pays when `revalue` is expensive.** With this cheap pricer, sequential (95 ms) beats naive and is in the same range as the parallel versions. Real pricers such as Monte Carlo or full revaluation should show the speedup. To see it, increase the loop in `revalue`.
- **Failure granularity follows task granularity.** Naive loses one revaluation per failure. Batched loses a whole chunk, and by-scenario loses a whole scenario. The demo's counts are 10 for each strategy, but batched and by-scenario then under-report loss for the affected chunk or scenario. Production code should record which tasks failed and either retry or flag those scenarios as incomplete. The code currently only counts failures.

## Caveats

- The timings come from a single machine and run. Treat them as relative, not absolute.
- The `CHUNK` size of 500 was not tuned. Try 100 to 5,000 against a more expensive pricer.
- `lossByScenario` for a scenario with failures is partial and shouldn't be used without checking `failures`.

## Possible next steps

- Sweep `CHUNK` size and plot it against runtime.
- Make the pricer more expensive, to model real revaluation, and re-run the comparison.
- Retry failed chunks and report which (scenario, chunk) pairs could not be priced.
- Try virtual threads (`Executors.newVirtualThreadPerTaskExecutor()`) for the naive strategy.
