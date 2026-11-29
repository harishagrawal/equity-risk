# Aggregate 1M synthetic positions. Starter outline (generate positions with a loop, then pipeline):
record RiskResult(String book, String ric, String scenarioId, double delta, double vega, double pnl) {}

List<RiskResult> results = /* generate 1_000_000 rows */;

// 1. Net delta per book
Map<String, Double> deltaByBook = results.stream()
    .collect(Collectors.groupingBy(RiskResult::book,
             Collectors.summingDouble(RiskResult::delta)));

// 2. Top 10 exposures (Comparator + sorted + limit)
List<RiskResult> top10 = results.stream()
    .sorted(Comparator.comparingDouble(RiskResult::pnl).reversed())
    .limit(10).toList();

// 3. Breach map: scenarioId -> books exceeding limit
Map<String, List<String>> breaches = results.stream()
    .filter(r -> r.pnl() < -limitFor(r.book()))
    .collect(Collectors.groupingBy(RiskResult::scenarioId,
             Collectors.mapping(RiskResult::book, Collectors.toList())));

// 4. Repeat #1 with .parallel() — time both, explain the difference.