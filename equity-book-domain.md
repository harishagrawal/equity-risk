# Domain Model
## Model a mini equity-book domain.

### Starter outline — complete it in any online Java runner or local JDK:

// sealed hierarchy + records + enum + builder + try-with-resources
enum AssetClass { EQUITY, INDEX, ETF }

sealed interface Instrument permits Equity, IndexFuture {}
record Equity(String ric, AssetClass assetClass) implements Instrument {}
record IndexFuture(String ric, java.time.LocalDate expiry) implements Instrument {}

record Position(Instrument instrument, String bookId, double quantity, double price) {
    double marketValue() { return quantity * price; }        // compact method
    static Position of(Instrument i, String book, double q, double px) { ... }
}

// Builder for a scenario definition (mutable construction → immutable result)
class Scenario { /* fields: name, ScenarioType type, List<Shock> shocks; build() returns record */ }

// Exhaustive switch over sealed hierarchy (Java 21)
static String describe(Instrument i) {
    return switch (i) { case Equity e -> ...; case IndexFuture f -> ...; };
}