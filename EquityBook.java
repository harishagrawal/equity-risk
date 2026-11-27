import java.time.LocalDate;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.TreeMap;

// Run with: java EquityBook.java   (JDK 21+)

public class EquityBook {

    // Exhaustive switch over the sealed hierarchy: no default needed.
    static String describe(Instrument i) {
        return switch (i) {
            case Equity e -> "Equity " + e.ric() + " (" + e.assetClass() + ")";
            case IndexFuture f -> "IndexFuture " + f.ric() + " exp " + f.expiry();
        };
    }

    public static void main(String[] args) {
        Equity vod = new Equity("VOD.L", AssetClass.EQUITY);
        Equity spy = new Equity("SPY.P", AssetClass.ETF);
        IndexFuture esz = new IndexFuture("ESZ6", LocalDate.of(2026, 12, 18));

        List<Position> positions = List.of(
                Position.of(vod, "BOOK1", 10_000, 0.72),
                Position.of(spy, "BOOK1", 500, 590.10),
                Position.of(esz, "BOOK2", -20, 6_100.00),
                Position.of(vod, "BOOK2", 25_000, 0.72));

        positions.forEach(p -> System.out.printf("%-40s qty=%,10.0f mv=%,14.2f%n",
                describe(p.instrument()), p.quantity(), p.marketValue()));
        System.out.println();

        Scenario crash = Scenario.builder()
                .name("Equity crash")
                .type(ScenarioType.STRESS)
                .shock(vod, -0.20)
                .shock(spy, -0.15)
                .shock(esz, -0.15)
                .build();

        try (ReportSession session = new ReportSession()) {
            BookReport base = session.open("Base market value");
            BookReport shocked = session.open(crash.name() + " [" + crash.type() + "]");
            for (Position p : positions) {
                base.add(p.bookId(), p.marketValue());
                shocked.add(p.bookId(), crash.shockedValue(p));
            }
        } // session closes here and prints the reports in the order they were opened
    }
}

enum AssetClass { EQUITY, INDEX, ETF }

enum ScenarioType { HISTORICAL, HYPOTHETICAL, STRESS }

sealed interface Instrument permits Equity, IndexFuture {}

record Equity(String ric, AssetClass assetClass) implements Instrument {
    Equity {
        Objects.requireNonNull(ric, "ric");
        Objects.requireNonNull(assetClass, "assetClass");
    }
}

record IndexFuture(String ric, LocalDate expiry) implements Instrument {
    IndexFuture {
        Objects.requireNonNull(ric, "ric");
        Objects.requireNonNull(expiry, "expiry");
    }
}

record Position(Instrument instrument, String bookId, double quantity, double price) {
    double marketValue() { return quantity * price; }

    static Position of(Instrument i, String book, double q, double px) {
        Objects.requireNonNull(i, "instrument");
        Objects.requireNonNull(book, "bookId");
        if (book.isBlank()) throw new IllegalArgumentException("bookId must not be blank");
        if (px < 0) throw new IllegalArgumentException("price must not be negative: " + px);
        return new Position(i, book, q, px);
    }
}

/** A price shock applied to one instrument, as a fractional move (-0.10 = -10%). */
record Shock(Instrument target, double pctMove) {
    Shock {
        Objects.requireNonNull(target, "target");
        if (pctMove <= -1.0) throw new IllegalArgumentException("pctMove must be > -1.0: " + pctMove);
    }
}

/** Immutable result of {@link Builder#build()}. */
record Scenario(String name, ScenarioType type, List<Shock> shocks) {
    Scenario {
        Objects.requireNonNull(name, "name");
        Objects.requireNonNull(type, "type");
        shocks = List.copyOf(shocks); // defensive copy, also null-hostile
    }

    static Builder builder() { return new Builder(); }

    /** Mutable construction, immutable result. */
    static final class Builder {
        private String name;
        private ScenarioType type;
        private final List<Shock> shocks = new ArrayList<>();

        Builder name(String name) { this.name = name; return this; }
        Builder type(ScenarioType type) { this.type = type; return this; }
        Builder shock(Instrument target, double pctMove) {
            shocks.add(new Shock(target, pctMove));
            return this;
        }

        Scenario build() {
            if (name == null || type == null) {
                throw new IllegalStateException("name and type are required");
            }
            return new Scenario(name, type, shocks);
        }
    }

    /** Revalued market value of a position under this scenario. */
    double shockedValue(Position p) {
        double move = shocks.stream()
                .filter(s -> s.target().equals(p.instrument()))
                .mapToDouble(Shock::pctMove)
                .sum();
        return p.marketValue() * (1.0 + move);
    }
}

/** Per-book totals under one title. */
final class BookReport {
    private final String title;
    private final Map<String, Double> totals = new TreeMap<>();

    BookReport(String title) { this.title = title; }

    void add(String bookId, double value) { totals.merge(bookId, value, Double::sum); }

    void print() {
        System.out.println("== " + title + " ==");
        totals.forEach((book, v) -> System.out.printf("  %-6s %,15.2f%n", book, v));
        System.out.println("== end " + title + " ==\n");
    }
}

/**
 * Resource that must be closed: collects reports and prints them on close, in the
 * order they were opened (try-with-resources would close separate resources in reverse).
 */
final class ReportSession implements AutoCloseable {
    private final List<BookReport> reports = new ArrayList<>();

    BookReport open(String title) {
        BookReport r = new BookReport(title);
        reports.add(r);
        return r;
    }

    @Override
    public void close() { reports.forEach(BookReport::print); }
}
