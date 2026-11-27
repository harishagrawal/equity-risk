# EquityBook.java

A mini equity-book domain model, written for the brief in `equity-book-domain.md`. It demonstrates sealed hierarchies, records, enums, a builder, an exhaustive `switch` and try-with-resources.

**Run:** `java EquityBook.java` (JDK 21+, single-file launcher)

The `public class EquityBook` must stay first in the file, because the launcher runs the first class it finds.

## Types

| Type | Kind | Purpose |
|---|---|---|
| `AssetClass` | enum | `EQUITY`, `INDEX`, `ETF` |
| `ScenarioType` | enum | `HISTORICAL`, `HYPOTHETICAL`, `STRESS` (not in the brief; added) |
| `Instrument` | sealed interface | Permits only `Equity` and `IndexFuture` |
| `Equity(ric, assetClass)` | record | A stock or ETF; rejects nulls |
| `IndexFuture(ric, expiry)` | record | A future on an index with an expiry date; rejects nulls |
| `Position(instrument, bookId, quantity, price)` | record | A holding in a book; `marketValue()` is `quantity * price` |
| `Shock(target, pctMove)` | record | A fractional price move on one instrument, e.g. `-0.20` for -20% (not in the brief; added) |
| `Scenario(name, type, shocks)` | record | Immutable scenario; built through `Scenario.builder()` |
| `Scenario.Builder` | class | Mutable, fluent construction of a `Scenario` |
| `BookReport` | class | Per-book totals under one title, with `print()` |
| `ReportSession` | `AutoCloseable` | Owns reports and prints them on close, in the order opened |

## Behavior worth knowing

- **Validation:** record constructors reject nulls. `Position.of(...)` also rejects a blank `bookId` and a negative price. `Shock` rejects a move of -100% or worse.
- **Builder:** `build()` throws `IllegalStateException` if `name` or `type` is missing. The shock list is copied with `List.copyOf`, so the built `Scenario` cannot be changed through the builder afterwards.
- **`Scenario.shockedValue(Position)`:** sums the `pctMove` of every shock whose target equals the position's instrument, then returns `marketValue * (1 + move)`. Shocks stack additively, not compounded.
- **`describe(Instrument)`:** an exhaustive `switch` with no `default`. Adding a third `Instrument` subtype stops the file compiling until the switch handles it.
- **Report ordering:** try-with-resources closes separate resources in reverse order. `ReportSession` is the single resource, so the reports print in the order they were opened.

## Sample data and output

`main` builds four positions: `VOD.L` in `BOOK1` and `BOOK2`, `SPY.P` in `BOOK1`, and a short of 20 `ESZ6` futures in `BOOK2`. It applies a stress scenario of -20% on `VOD.L` and -15% on `SPY.P` and `ESZ6`.

```
== Base market value ==
  BOOK1       302,250.00
  BOOK2      -104,000.00
== end Base market value ==

== Equity crash [STRESS] ==
  BOOK1       256,552.50
  BOOK2       -89,300.00
== end Equity crash [STRESS] ==
```

`BOOK2` is net short because of the futures position, so the crash makes its value less negative.

## Limitations

- Prices and quantities are `double`, which is fine for a demo but not for real money. Production code would use `BigDecimal` or fixed-point.
- `ReportSession.close()` prints straight to `System.out`. It is not injectable or testable.
- `Shock` targets a single instrument. It cannot shock a whole `AssetClass`.

See `approach-and-learning.md` for the reasoning behind these choices and what they teach.
