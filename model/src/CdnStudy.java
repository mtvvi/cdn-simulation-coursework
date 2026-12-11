package cdn.model;

import java.io.BufferedWriter;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.PriorityQueue;
import java.util.SplittableRandom;

/** Discrete-event simulation of an origin server and three regional CDN caches. */
public final class CdnStudy {
    static final double[] DIRECT_RTT = {0.080, 0.160, 0.240};
    static final double[] EDGE_RTT = {0.020, 0.030, 0.040};
    static final double[] BACKBONE_RTT = {0.060, 0.140, 0.220};
    static final int CATALOG_SIZE = 1000;
    static final double BIN_SECONDS = 60;

    record Scenario(String name, boolean cdn, double rate, boolean burst,
                    double cacheMiB, double ttl, double alpha, int warmup, int horizon) { }
    record Request(double at, int region, int object, double processing) { }
    record Update(double at, int object) { }

    record Trace(double[] sizeMiB, List<Request> requests, List<Update> updates, long fingerprint) {
        static Trace generate(Scenario scenario, long seed) {
            SplittableRandom catalog = new SplittableRandom(20261027);
            double[] size = new double[CATALOG_SIZE];
            for (int i = 0; i < size.length; i++) {
                double draw = catalog.nextDouble();
                size[i] = draw < 0.60 ? 0.1 : draw < 0.90 ? 0.5 : 2;
            }
            double[] cdf = new double[size.length];
            double total = 0;
            for (int i = 0; i < cdf.length; i++) {
                total += Math.pow(i + 1, -scenario.alpha());
                cdf[i] = total;
            }
            for (int i = 0; i < cdf.length; i++) cdf[i] /= total;
            SplittableRandom arrivals = new SplittableRandom(seed);
            SplittableRandom content = new SplittableRandom(seed + 11_001);
            SplittableRandom processing = new SplittableRandom(seed + 22_001);
            SplittableRandom versioning = new SplittableRandom(seed + 33_001);
            List<Request> requests = new ArrayList<>();
            long fingerprint = 0xcbf29ce484222325L;
            double at = 0;
            int[] ends = scenario.burst() ? new int[]{2400, 2700, scenario.horizon()}
                                           : new int[]{scenario.horizon()};
            for (int segment = 0; segment < ends.length; segment++) {
                double rate = scenario.burst() && segment == 1 ? 120 : scenario.rate();
                while ((at += exponential(arrivals) / rate) < ends[segment]) {
                    double region = content.nextDouble();
                    int object = content.nextDouble() < 0.8 ? sample(cdf, content) : -1;
                    Request request = new Request(at, region < 0.5 ? 0 : region < 0.8 ? 1 : 2,
                                                  object, exponential(processing) * (object < 0 ? 0.05 : 0.03));
                    requests.add(request);
                    fingerprint = fingerprint * 1099511628211L ^ Double.doubleToLongBits(at);
                    fingerprint = fingerprint * 1099511628211L ^ request.region();
                    fingerprint = fingerprint * 1099511628211L ^ object;
                    fingerprint = fingerprint * 1099511628211L ^ Double.doubleToLongBits(request.processing());
                }
                at = ends[segment];
            }
            List<Update> updates = new ArrayList<>();
            for (double t = 60; t <= scenario.horizon() + 120; t += 60) {
                int object = sample(cdf, versioning);
                updates.add(new Update(t, object));
                fingerprint = fingerprint * 1099511628211L ^ object;
            }
            return new Trace(size, requests, updates, fingerprint);
        }

        static double exponential(SplittableRandom random) {
            return -Math.log1p(-random.nextDouble());
        }

        static int sample(double[] cdf, SplittableRandom random) {
            int i = Arrays.binarySearch(cdf, random.nextDouble());
            return i < 0 ? -i - 1 : i;
        }
    }

    record CacheEntry(double size, int version, double expires) { }
    static final class Cache {
        final double capacity;
        final double ttl;
        final LinkedHashMap<Integer, CacheEntry> entries = new LinkedHashMap<>(16, 0.75f, true);
        double used;

        Cache(double capacity, double ttl) {
            this.capacity = capacity;
            this.ttl = ttl;
        }

        CacheEntry get(int object, double now) {
            CacheEntry value = entries.get(object);
            if (value != null && value.expires() <= now) {
                entries.remove(object);
                used -= value.size();
                return null;
            }
            return value;
        }

        void store(int object, double size, int version, double now) {
            if (size > capacity) return;
            CacheEntry old = get(object, now);
            if (old != null) {
                if (old.version() >= version) return;
                entries.remove(object);
                used -= old.size();
            }
            while (used + size > capacity + 1e-9) {
                var iterator = entries.values().iterator();
                used -= iterator.next().size();
                iterator.remove();
            }
            entries.put(object, new CacheEntry(size, version, now + ttl));
            used += size;
        }
    }

    static final class Job {
        final Request request;
        final boolean viaEdge;
        int servedVersion;
        Job(Request request, boolean viaEdge) {
            this.request = request;
            this.viaEdge = viaEdge;
        }
    }

    static final class Resource {
        final int slots;
        final int queueLimit;
        final ArrayDeque<Job> waiting = new ArrayDeque<>();
        int busy;
        int peakQueue;
        double previous;
        double busyArea;
        double queueArea;
        final double warmup, horizon;
        final double[] timelineQueue;

        Resource(int slots, int queueLimit, int warmup, int horizon, boolean timeline) {
            this.slots = slots;
            this.queueLimit = queueLimit;
            this.warmup = warmup;
            this.horizon = horizon;
            timelineQueue = timeline ? new double[(int) Math.ceil(horizon / BIN_SECONDS)] : null;
        }

        void observe(double now) {
            double from = Math.max(previous, warmup), to = Math.min(now, horizon);
            if (from < to) {
                busyArea += busy * (to - from);
                queueArea += waiting.size() * (to - from);
                if (timelineQueue != null && !waiting.isEmpty()) {
                    int bin = (int) (from / BIN_SECONDS);
                    while (from < to && bin < timelineQueue.length) {
                        double end = Math.min(to, (bin + 1) * BIN_SECONDS);
                        timelineQueue[bin++] += waiting.size() * (end - from);
                        from = end;
                    }
                }
            }
            previous = now;
        }

        void enqueue(Job job, double now) {
            waiting.addLast(job);
            if (now >= warmup && now < horizon) peakQueue = Math.max(peakQueue, waiting.size());
        }

        double utilization() { return busyArea / (slots * (horizon - warmup)); }
        double meanQueue() { return queueArea / (horizon - warmup); }
    }

    static final class Samples {
        double[] values = new double[128];
        double sum;
        int count;
        void add(double value) {
            if (count == values.length) values = Arrays.copyOf(values, values.length * 2);
            values[count++] = value;
            sum += value;
        }
        double mean() { return count == 0 ? Double.NaN : sum / count; }
        double p95() {
            if (count == 0) return Double.NaN;
            Arrays.sort(values, 0, count);
            return values[(int) Math.ceil(0.95 * count) - 1];
        }
    }

    static final class Metrics {
        int arrived, ok, originRejected, edgeRejected, originCalls, originServed;
        int checks, hits, staticOk, stale, coasting;
        double originMiB;
        final Samples latency = new Samples();
        final Samples[] byRegion = {new Samples(), new Samples(), new Samples()};
        final Samples hitLatency = new Samples(), missLatency = new Samples();
    }

    static final class Minute {
        int arrived, rejected;
        final Samples latency = new Samples();
    }

    static final class Result {
        static final String HEADER = "scenario,rep,seed,fingerprint,cdn,rate,burst,cache_mib,ttl_s,alpha,warmup_s,horizon_s,"
            + "arrived,ok,origin_rejected,edge_rejected,origin_calls,origin_served,origin_mib,checks,hits,static_ok,stale,drained,"
            + "mean_ms,p95_ms,p95_a_ms,p95_b_ms,p95_c_ms,hit_mean_ms,miss_mean_ms,"
            + "origin_util,origin_q_mean,origin_q_peak,edge_util,edge_q_peak,finished_at_s";
        final Scenario scenario;
        final Trace trace;
        final Metrics m;
        final Resource origin;
        final Resource[] edges;
        final Minute[] minutes;
        final double finishedAt;

        Result(Scenario scenario, Trace trace, Metrics m, Resource origin, Resource[] edges,
               Minute[] minutes, double finishedAt) {
            this.scenario = scenario;
            this.trace = trace;
            this.m = m;
            this.origin = origin;
            this.edges = edges;
            this.minutes = minutes;
            this.finishedAt = finishedAt;
        }

        String row(int rep, long seed) {
            double edgeUtil = Arrays.stream(edges).mapToDouble(Resource::utilization).average().orElseThrow();
            int edgePeak = Arrays.stream(edges).mapToInt(r -> r.peakQueue).max().orElseThrow();
            return csv(scenario.name(), rep, seed, Long.toUnsignedString(trace.fingerprint(), 16),
                scenario.cdn(), scenario.rate(), scenario.burst(), scenario.cacheMiB(), scenario.ttl(),
                scenario.alpha(), scenario.warmup(), scenario.horizon(), m.arrived, m.ok, m.originRejected,
                m.edgeRejected, m.originCalls, m.originServed, m.originMiB, m.checks, m.hits, m.staticOk,
                m.stale, m.coasting, 1000 * m.latency.mean(), 1000 * m.latency.p95(),
                1000 * m.byRegion[0].p95(), 1000 * m.byRegion[1].p95(), 1000 * m.byRegion[2].p95(),
                1000 * m.hitLatency.mean(), 1000 * m.missLatency.mean(), origin.utilization(),
                origin.meanQueue(), origin.peakQueue, edgeUtil, edgePeak, finishedAt);
        }
    }

    enum Kind { UPDATE, ARRIVE, EDGE_ARRIVE, EDGE_CHECK, ORIGIN_ARRIVE, ORIGIN_SENT, FILL, EDGE_SENT, ORIGIN_REJECTED, EDGE_REJECTED, FINISH }
    record Event(double at, long order, Kind kind, Job job, int argument) { }

    static final class Simulation {
        final Scenario s;
        final Trace trace;
        final int[] version;
        final Cache[] caches = new Cache[3];
        final Resource origin;
        final Resource[] edges = new Resource[3];
        final Minute[] minutes;
        final Metrics metrics = new Metrics();
        final PriorityQueue<Event> calendar = new PriorityQueue<>(
            Comparator.comparingDouble(Event::at).thenComparingLong(Event::order));
        double now;
        long sequence;
        int next, pending;
        int allSuccess, allRejected;
        final boolean captureTimeline;

        Simulation(Scenario scenario, Trace trace, boolean captureTimeline) {
            s = scenario;
            this.trace = trace;
            this.captureTimeline = captureTimeline;
            version = new int[trace.sizeMiB().length];
            Arrays.fill(version, 1);
            origin = new Resource(4, 500, s.warmup(), s.horizon(), captureTimeline);
            for (int i = 0; i < edges.length; i++) {
                edges[i] = new Resource(8, 200, s.warmup(), s.horizon(), false);
                caches[i] = new Cache(s.cacheMiB(), s.ttl());
            }
            minutes = captureTimeline ? new Minute[(int) Math.ceil(s.horizon() / BIN_SECONDS)] : new Minute[0];
            Arrays.setAll(minutes, i -> new Minute());
            for (Update u : trace.updates()) add(u.at(), Kind.UPDATE, null, u.object());
            scheduleNext();
        }

        void add(double at, Kind kind, Job job, int arg) {
            if (!Double.isFinite(at) || at < now) throw new IllegalStateException("Invalid event time");
            calendar.add(new Event(at, sequence++, kind, job, arg));
        }

        void scheduleNext() {
            if (next < trace.requests().size()) add(trace.requests().get(next).at(), Kind.ARRIVE, null, next++);
        }

        boolean hasWork() {
            return pending > 0 || next < trace.requests().size()
                || (!trace.requests().isEmpty() && allSuccess + allRejected < trace.requests().size());
        }

        double nextTime() { return hasWork() ? calendar.element().at() : Double.NaN; }

        void step() {
            Event event = calendar.remove();
            now = event.at();
            Job job = event.job();
            switch (event.kind()) {
                case UPDATE -> version[event.argument()]++;
                case ARRIVE -> arrive(trace.requests().get(event.argument()));
                case EDGE_ARRIVE -> edgeArrive(job);
                case EDGE_CHECK -> checkCache(job);
                case ORIGIN_ARRIVE -> originArrive(job);
                case ORIGIN_SENT -> originSent(job);
                case FILL -> fill(job);
                case EDGE_SENT -> edgeSent(job, event.argument());
                case ORIGIN_REJECTED -> {
                    if (job.viaEdge) {
                        releaseEdge(job);
                        add(now + EDGE_RTT[job.request.region()] / 2, Kind.EDGE_REJECTED, job, 0);
                    } else finish(job, false, false);
                }
                case EDGE_REJECTED -> finish(job, false, false);
                case FINISH -> finish(job, true, event.argument() == 1);
            }
        }

        Result result() {
            if (hasWork() || pending != 0 || origin.busy != 0 || !origin.waiting.isEmpty()
                    || Arrays.stream(edges).anyMatch(e -> e.busy != 0 || !e.waiting.isEmpty())
                    || trace.requests().size() != allSuccess + allRejected
                    || metrics.arrived != metrics.ok + metrics.originRejected + metrics.edgeRejected
                    || metrics.originCalls != metrics.originServed + metrics.originRejected
                    || metrics.hits > metrics.checks || metrics.stale > metrics.staticOk) {
                throw new IllegalStateException("Simulation balance violation");
            }
            origin.observe(Math.max(now, s.horizon()));
            for (Resource edge : edges) edge.observe(Math.max(now, s.horizon()));
            return new Result(s, trace, metrics, origin, edges, minutes, now);
        }

        boolean measured(Job job) { return job.request.at() >= s.warmup(); }
        double size(Job job) { return job.request.object() == -1 ? 0.02 : trace.sizeMiB()[job.request.object()]; }
        Minute minute(Job job) { return minutes[(int) (job.request.at() / BIN_SECONDS)]; }

        void arrive(Request request) {
            scheduleNext();
            Job job = new Job(request, s.cdn() && request.object() >= 0);
            pending++;
            if (measured(job)) {
                metrics.arrived++;
                if (captureTimeline) minute(job).arrived++;
            }
            int region = request.region();
            if (job.viaEdge) add(now + EDGE_RTT[region] / 2, Kind.EDGE_ARRIVE, job, 0);
            else add(now + DIRECT_RTT[region] / 2, Kind.ORIGIN_ARRIVE, job, 0);
        }

        void edgeArrive(Job job) {
            Resource edge = edges[job.request.region()];
            edge.observe(now);
            if (edge.busy < edge.slots) startEdge(job);
            else if (edge.waiting.size() < edge.queueLimit) edge.enqueue(job, now);
            else {
                if (measured(job)) metrics.edgeRejected++;
                add(now + EDGE_RTT[job.request.region()] / 2, Kind.EDGE_REJECTED, job, 0);
            }
        }

        void startEdge(Job job) {
            edges[job.request.region()].busy++;
            add(now + 0.002, Kind.EDGE_CHECK, job, 0);
        }

        void checkCache(Job job) {
            if (measured(job)) metrics.checks++;
            int region = job.request.region();
            CacheEntry entry = caches[region].get(job.request.object(), now);
            if (entry == null) add(now + BACKBONE_RTT[region] / 2, Kind.ORIGIN_ARRIVE, job, 0);
            else {
                job.servedVersion = entry.version();
                if (measured(job)) metrics.hits++;
                sendToClient(job, true);
            }
        }

        void originArrive(Job job) {
            origin.observe(now);
            if (measured(job)) metrics.originCalls++;
            if (origin.busy < origin.slots) startOrigin(job);
            else if (origin.waiting.size() < origin.queueLimit) origin.enqueue(job, now);
            else {
                if (measured(job)) metrics.originRejected++;
                int region = job.request.region();
                if (job.viaEdge) add(now + BACKBONE_RTT[region] / 2, Kind.ORIGIN_REJECTED, job, 0);
                else add(now + DIRECT_RTT[region] / 2, Kind.ORIGIN_REJECTED, job, 0);
            }
        }

        void startOrigin(Job job) {
            origin.busy++;
            if (measured(job)) {
                metrics.originServed++;
                metrics.originMiB += size(job);
            }
            add(now + job.request.processing() + size(job) / (job.viaEdge ? 50 : 10), Kind.ORIGIN_SENT, job, 0);
        }

        void originSent(Job job) {
            origin.observe(now);
            origin.busy--;
            if (!origin.waiting.isEmpty()) startOrigin(origin.waiting.removeFirst());
            if (job.request.object() >= 0) job.servedVersion = version[job.request.object()];
            int region = job.request.region();
            if (job.viaEdge) add(now + BACKBONE_RTT[region] / 2, Kind.FILL, job, 0);
            else add(now + DIRECT_RTT[region] / 2, Kind.FINISH, job, 0);
        }

        void fill(Job job) {
            caches[job.request.region()].store(job.request.object(), size(job), job.servedVersion, now);
            sendToClient(job, false);
        }

        void sendToClient(Job job, boolean hit) {
            add(now + size(job) / 20, Kind.EDGE_SENT, job, hit ? 1 : 0);
        }

        void edgeSent(Job job, int hit) {
            releaseEdge(job);
            add(now + EDGE_RTT[job.request.region()] / 2, Kind.FINISH, job, hit);
        }

        void releaseEdge(Job job) {
            Resource edge = edges[job.request.region()];
            edge.observe(now);
            edge.busy--;
            if (!edge.waiting.isEmpty()) startEdge(edge.waiting.removeFirst());
        }

        void finish(Job job, boolean success, boolean hit) {
            pending--;
            if (success) allSuccess++; else allRejected++;
            if (!measured(job)) return;
            if (now >= s.horizon()) metrics.coasting++;
            if (!success) {
                if (captureTimeline) minute(job).rejected++;
                return;
            }
            metrics.ok++;
            double latency = now - job.request.at();
            metrics.latency.add(latency);
            metrics.byRegion[job.request.region()].add(latency);
            if (job.viaEdge) {
                if (hit) metrics.hitLatency.add(latency); else metrics.missLatency.add(latency);
            }
            if (job.request.object() >= 0) {
                metrics.staticOk++;
                if (job.servedVersion < version[job.request.object()]) metrics.stale++;
            }
            if (captureTimeline) minute(job).latency.add(latency);
        }
    }

    /** Bridge used by a cyclic event on the AnyLogic presentation. */
    public static final class LivePair {
        private final Simulation direct, cached;
        private final long seed;
        private Result directResult, cachedResult;

        public LivePair(long seed, double rate, double cacheMiB, double ttl, boolean burst) {
            this.seed = seed;
            Scenario first = pair("demo_direct", false, rate, burst, 1.1, 600, 4200);
            Scenario second = scenario("demo_cdn", true, rate, burst, cacheMiB, ttl, 1.1, 600, 4200);
            Trace input = Trace.generate(first, seed);
            direct = new Simulation(first, input, false);
            cached = new Simulation(second, input, false);
        }

        public boolean advanceThrough(double seconds) {
            advance(direct, seconds);
            advance(cached, seconds);
            if (directResult == null && !direct.hasWork() && !cached.hasWork()) {
                directResult = direct.result();
                cachedResult = cached.result();
            }
            return directResult != null;
        }

        private static void advance(Simulation sim, double seconds) {
            while (sim.hasWork() && sim.nextTime() <= seconds) sim.step();
        }

        public String describe(boolean cdn) {
            Simulation sim = cdn ? cached : direct;
            Result completed = cdn ? cachedResult : directResult;
            Metrics m = sim.metrics;
            var locale = java.util.Locale.forLanguageTag("ru-RU");
            String p95 = completed == null ? "после завершения"
                : String.format(locale, "%.1f мс", 1000 * m.latency.p95());
            String mean = m.ok == 0 ? "—" : String.format(locale, "%.1f мс", 1000 * m.latency.mean());
            String hit = m.checks == 0 ? "—" : String.format(locale, "%.1f %%", 100.0 * m.hits / m.checks);
            return String.format(locale,
                "Запросов выборки: %,d%nУспешных ответов: %,d%nОтказов: %,d%nОбращений к origin: %,d%nСреднее время ответа: %s%n95-й процентиль: %s%nПопадания в кэш: %s",
                m.arrived, m.ok, m.originRejected + m.edgeRejected, m.originCalls, mean, p95, hit);
        }

        public String csv() {
            if (directResult == null) throw new IllegalStateException("Still running");
            return Result.HEADER + System.lineSeparator() + directResult.row(1, seed)
                + System.lineSeparator() + cachedResult.row(1, seed) + System.lineSeparator();
        }
    }

    static Result simulate(Scenario s, Trace trace, boolean timeline) {
        Simulation sim = new Simulation(s, trace, timeline);
        while (sim.hasWork()) sim.step();
        return sim.result();
    }

    static Scenario scenario(String name, boolean cdn, double rate, boolean burst,
                             double cache, double ttl, double alpha, int warmup, int horizon) {
        if (!Double.isFinite(rate) || !Double.isFinite(cache) || !Double.isFinite(ttl) || !Double.isFinite(alpha)
            || rate <= 0 || cache < 0 || ttl <= 0 || alpha < 0 || warmup < 0 || horizon <= warmup
            || (burst && horizon < 2700)) throw new IllegalArgumentException("Invalid experiment parameters");
        return new Scenario(name, cdn, rate, burst, cache, ttl, alpha, warmup, horizon);
    }

    static Scenario pair(String name, boolean cdn, double rate, boolean burst, double alpha, int warmup, int horizon) {
        return scenario(name, cdn, rate, burst, 100, 60, alpha, warmup, horizon);
    }

    static String csv(Object... values) {
        StringBuilder out = new StringBuilder();
        for (Object value : values) {
            if (out.length() != 0) out.append(',');
            if (!(value instanceof Double d) || Double.isFinite(d)) out.append(value);
        }
        return out.toString();
    }

    static List<Scenario> studyScenarios() {
        List<Scenario> scenarios = new ArrayList<>();
        for (boolean cdn : new boolean[]{false, true}) {
            String prefix = cdn ? "cdn" : "direct";
            for (int rate : new int[]{10, 30, 60, 120}) scenarios.add(pair(prefix + "_" + rate, cdn, rate, false, 1.1, 600, 4200));
            scenarios.add(pair(prefix + "_burst", cdn, 30, true, 1.1, 600, 4200));
            scenarios.add(pair(prefix + "_cold", cdn, 30, false, 1.1, 0, 3600));
            scenarios.add(pair(prefix + "_warm1200", cdn, 30, false, 1.1, 1200, 4200));
            for (double alpha : new double[]{0.8, 1.4})
                scenarios.add(pair(prefix + "_alpha" + alpha, cdn, 30, false, alpha, 600, 4200));
        }
        for (int cache : new int[]{0, 20, 100, 300}) {
            for (int ttl : new int[]{10, 60, 300}) {
                if (cache == 0 && ttl != 60 || cache == 100 && ttl == 60) continue;
                scenarios.add(scenario("cdn_cache" + cache + "_ttl" + ttl, true, 30, false, cache, ttl, 1.1, 600, 4200));
            }
        }
        return scenarios;
    }

    static void runStudy(Path output, int reps) throws IOException {
        Files.createDirectories(output);
        try (BufferedWriter runs = Files.newBufferedWriter(output.resolve("runs.csv"));
             BufferedWriter timeline = Files.newBufferedWriter(output.resolve("minutes.csv"))) {
            runs.write(Result.HEADER + "\n");
            timeline.write("scenario,rep,seed,minute,arrived,rejected,ok,mean_ms,p95_ms,origin_q_mean\n");
            for (int rep = 1; rep <= reps; rep++) {
                long seed = 261211L + rep * 100_003L;
                Map<String, Trace> traces = new java.util.HashMap<>();
                for (Scenario scenario : studyScenarios()) {
                    String key = csv(scenario.rate(), scenario.burst(), scenario.alpha(), scenario.horizon());
                    Trace trace = traces.computeIfAbsent(key, k -> Trace.generate(scenario, seed));
                    boolean detailed = scenario.name().endsWith("_burst") || scenario.name().endsWith("_cold");
                    Result result = simulate(scenario, trace, detailed);
                    runs.write(result.row(rep, seed) + "\n");
                    if (detailed) {
                        for (int i = 0; i < result.minutes.length; i++) {
                            Minute minute = result.minutes[i];
                            timeline.write(csv(scenario.name(), rep, seed, i, minute.arrived, minute.rejected,
                                minute.latency.count, 1000 * minute.latency.mean(), 1000 * minute.latency.p95(),
                                result.origin.timelineQueue[i] / BIN_SECONDS) + "\n");
                        }
                    }
                }
                runs.flush();
                timeline.flush();
                System.out.printf("Completed replication %d/%d%n", rep, reps);
            }
        }
    }

    public static void main(String[] args) throws IOException {
        if (args.length == 1 && args[0].equals("--help")) {
            System.out.println("java -jar CdnStudy.jar OUTPUT_DIR REPLICATIONS");
            System.out.println("java -jar CdnStudy.jar compare OUTPUT_CSV SEED RATE CACHE_MIB TTL_S [burst]");
            return;
        }
        if (args.length >= 1 && args[0].equals("compare")) {
            runComparison(args);
            return;
        }
        if (args.length != 2) throw new IllegalArgumentException("Use --help for the available commands");
        int reps = Integer.parseInt(args[1]);
        if (reps <= 0) throw new IllegalArgumentException("REPLICATIONS must be positive");
        runStudy(Path.of(args[0]), reps);
    }
    private static void runComparison(String[] args) throws IOException {
        boolean burst = args.length == 7 && args[6].equals("burst");
        if (args.length != 6 && !burst)
            throw new IllegalArgumentException("Usage: compare OUTPUT_CSV SEED RATE CACHE_MIB TTL_S [burst]");
        LivePair pair = new LivePair(Long.parseLong(args[2]), Double.parseDouble(args[3]),
                                    Double.parseDouble(args[4]), Double.parseDouble(args[5]), burst);
        if (!pair.advanceThrough(Double.POSITIVE_INFINITY))
            throw new IllegalStateException("Pair did not finish");
        Path out = Path.of(args[1]).toAbsolutePath();
        Files.createDirectories(out.getParent());
        Files.writeString(out, pair.csv());
        System.out.println("Без CDN");
        System.out.println(pair.describe(false));
        System.out.println();
        System.out.println("С CDN");
        System.out.println(pair.describe(true));
    }

}
