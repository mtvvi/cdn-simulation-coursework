package cdn.model;

import java.io.BufferedWriter;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.SplittableRandom;

public final class ModelCheck {
    private static void check(boolean value, String test) {
        if (!value) throw new IllegalStateException(test);
    }

    private static void near(double actual, double expected, double tolerance, String test) {
        check(Math.abs(actual - expected) < tolerance, test + " | expected " + expected + ", got " + actual);
    }

    private static CdnStudy.Result trace(boolean cdn, double cache, double ttl, double[] sizes,
                                         List<CdnStudy.Request> requests, List<CdnStudy.Update> updates) {
        var scenario = CdnStudy.scenario("verification", cdn, 30, false, cache, ttl, 1.1, 0, 100);
        return CdnStudy.simulate(scenario, new CdnStudy.Trace(sizes, requests, updates, 0), false);
    }

    private static CdnStudy.Request request(double arrival, int object) {
        return new CdnStudy.Request(arrival, 0, object, 0.030);
    }

    static void deterministic() {
        var direct = trace(false,100,60,new double[]{0.5},List.of(request(0,0)),List.of());
        near(direct.m.latency.mean(),0.160,1e-8,"Direct route: 80 ms RTT + 30 ms processing + 50 ms transmission");
        check(direct.m.originCalls == 1 && direct.m.hits == 0,"Direct route metrics");
        var via = trace(true,100,60,new double[]{0.5},List.of(request(0,0),request(1,0)),List.of());
        near(via.m.missLatency.mean(),0.147,1e-8,"Cache miss: full route");
        near(via.m.hitLatency.mean(),0.047,1e-8,"Cache hit: no origin");
        check(via.m.originCalls == 1 && via.m.hits == 1,"Cache hit metrics");
        var expiry = trace(true,100,1,new double[]{0.5},
            List.of(request(0,0),request(0.9,0),request(1.3,0)),List.of(new CdnStudy.Update(0.5,0)));
        check(expiry.m.originCalls == 2 && expiry.m.hits == 1 && expiry.m.stale == 1,"TTL does not extend on hit");
        var withoutCache = trace(true,0,60,new double[]{0.5},List.of(request(0,0),request(1,0)),List.of());
        check(withoutCache.m.hits == 0 && withoutCache.m.originCalls == 2,"Zero capacity");
        var lru = new CdnStudy.Cache(1.0,60);
        lru.store(0,0.5,2,0); lru.store(1,0.5,1,1);
        lru.get(0,2); lru.store(2,0.5,1,3);
        check(lru.get(1,3) == null && lru.get(0,3) != null,"LRU order");
        lru.store(0,0.5,1,4);
        check(lru.get(0,4).version() == 2,"Late miss cannot overwrite a current newer version");
        near(lru.get(0,4).expires(),60,1e-8,"Late miss cannot extend TTL");
        var batch = new ArrayList<CdnStudy.Request>();
        for (int n=0; n<505; n++) batch.add(request(0,0));
        var overflow = trace(false,100,60,new double[]{0.5},batch,List.of());
        check(overflow.m.originRejected == 1 && overflow.m.ok == 504 && overflow.origin.peakQueue == 500,
              "Four servers and FIFO limit of 500");
        var edgeBatch = new ArrayList<CdnStudy.Request>();
        for (int n=0; n<209; n++) edgeBatch.add(request(0,0));
        var edgeOverflow = trace(true,0,60,new double[]{0.5},edgeBatch,List.of());
        check(edgeOverflow.m.edgeRejected == 1 && edgeOverflow.m.ok == 208
            && edgeOverflow.edges[0].peakQueue == 200,"Eight edge servers and FIFO limit of 200");
        System.out.println("PASS: direct, miss, hit, TTL/version, zero cache, LRU, two queue limits");
    }

    static void erlang(Path csv) throws IOException {
        final double lambda = 100, service = 0.03, a = lambda * service, rho = a / 4;
        double term = 1, sum = 1;
        for (int k = 1; k < 4; k++) {
            term *= a / k;
            sum += term;
        }
        double tail = term * a / 4 / (1 - rho);
        double pWait = tail / (sum + tail);
        double wq = pWait / (4 / service - lambda);
        double expectedQueue = lambda * wq, expectedMs = 1000 * (0.080 + service + wq);
        double qSum = 0, timeSum = 0, utilSum = 0;
        var scenario = CdnStudy.pair("mm4",false,lambda,false,1.1,600,4200);
        try (BufferedWriter out = Files.newBufferedWriter(csv)) {
            out.write("rep,seed,origin_util,origin_q_mean,mean_ms,erlang_util,erlang_q_mean,erlang_mean_ms,rejected\n");
            for (int rep = 1; rep <= 20; rep++) {
                long seed = 809017L + 100_003L * rep;
                var arrivals = new SplittableRandom(seed);
                var services = new SplittableRandom(seed+22_001);
                var requests = new ArrayList<CdnStudy.Request>();
                double at = 0;
                while ((at += CdnStudy.Trace.exponential(arrivals)/lambda) < scenario.horizon()) {
                    requests.add(new CdnStudy.Request(at,0,0,CdnStudy.Trace.exponential(services)*service));
                }
                var trace = new CdnStudy.Trace(new double[]{0},requests,List.of(),0);
                var result = CdnStudy.simulate(scenario,trace,false);
                qSum += result.origin.meanQueue();
                timeSum += 1000*result.m.latency.mean();
                utilSum += result.origin.utilization();
                check(result.m.originRejected==0,"Queue 500 should not bind in the analytical specialization");
                out.write(CdnStudy.csv(rep,seed,result.origin.utilization(),result.origin.meanQueue(),
                    1000*result.m.latency.mean(),rho,expectedQueue,expectedMs,result.m.originRejected)+"\n");
            }
        }
        near(qSum/20,expectedQueue,0.035,"Erlang C mean queue");
        near(timeSum/20,expectedMs,0.4,"Erlang C mean response");
        near(utilSum/20,rho,0.003,"Erlang C utilization");
        System.out.printf(java.util.Locale.ROOT,
            "PASS Erlang C: utilization %.5f vs %.5f, queue %.5f vs %.5f, mean %.5f vs %.5f ms%n",
            utilSum/20,rho,qSum/20,expectedQueue,timeSum/20,expectedMs);
    }

    public static void main(String[] args) throws IOException {
        if (args.length != 1) throw new IllegalArgumentException("Usage: java -cp CdnStudy.jar cdn.model.ModelCheck erlang.csv");
        deterministic();
        erlang(Path.of(args[0]));
    }
}
