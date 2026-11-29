# Revalue 10,000 positions under 100 scenarios in parallel and aggregate safely. Starter outline:

int cores = Runtime.getRuntime().availableProcessors();
ExecutorService pool = Executors.newFixedThreadPool(cores, named("reval-%d"));

List<CompletableFuture<Double>> futures = scenarios.stream()
    .flatMap(s -> positions.stream().map(p ->
        CompletableFuture.supplyAsync(() -> revalue(p, s), pool)))   // 1M tasks
    .toList();

// fan-in: aggregate with ConcurrentHashMap / LongAdder as you go (streaming)
ConcurrentHashMap<String, Double> lossByScenario = new ConcurrentHashMap<>();
futures.forEach(f -> f.thenAccept(loss -> lossByScenario.merge(scenario, loss, Double::sum)));

CompletableFuture.allOf(futures.toArray(CompletableFuture[]::new))
    .orTimeout(20, TimeUnit.MINUTES)
    .join();   // then inspect failures via futures' exceptionally

// Improvements to try: batch per (position, scenario-chunk) to cut task count;
// compare vs partitioning positions across 100 scenario threads;
// re-run pool size 4 / cores / cores*2 and plot runtime.
