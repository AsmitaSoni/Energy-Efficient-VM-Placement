import java.io.IOException;
import java.nio.file.*;
import java.util.*;
import java.util.function.Supplier;

public class FinalVmPlacement {

    static class Cfg {

        int nPm = 20, nVm = 60, horizon = 288;
        boolean hetero = false;
        double pmCpu = 16, pmRam = 64, pmBw = 10, pmSto = 2000;
        double pIdle = 100, pMax = 200, pSleep = 10, eWake = 20;
        double stepMin = 5;

        double tHard = 0.90, tUp = 0.80;
        double gamma = 0.90;
        double epsU = 1e-6, minBeta = 1e-3;
        double peakPct = 95; int histLen = 24;

        double wFloor = 0.05;
        boolean sleepersCompete = false;

        double[] coef = {0.25, 0.20, 0.10, 0.15, 0.30};
        double[] refFloor = {1e-3, 1e-2, 1, 1, 1};

        int n = 30, T = 100, L = 20;
        double c1 = 1.5, c2 = 1.5, wMax = 0.9, wMin = 0.4, vMax = 0.15, epsImp = 1e-4, restartFrac = 0.20;
        String schedule = "sqrt";

        int nTrain = 4, nVal = 8, nTest = 30, runs = 3;
        long seed = 42;

        double[][] ahp = {
                {1, 3, 3, 2, 2},
                {1.0 / 3, 1, 1, 0.5, 0.5},
                {1.0 / 3, 1, 1, 0.5, 0.5},
                {0.5, 2, 2, 1, 1},
                {0.5, 2, 2, 1, 1}};
        double dtH() { return stepMin / 60.0; }
    }

    static final int NC = 5;
    static final String[] CRIT = {"Energy", "Wastage", "Migration", "Overload", "SLA"};
    static final String[] MET = {"energy", "slav", "mig", "over", "rej"};

    static class PMSpec { double cpu, ram, bw, sto, migBw, pIdle, pMax; }

    static class VM {
        int id, arrival, departure;
        double reqCpu, reqRam, bw = 0.1, sto = 20;
        double[] cpu, ram;
        double cpuAt(int t) { return cpu[Math.min(Math.max(t - arrival, 0), cpu.length - 1)]; }
        double ramAt(int t) { return ram[Math.min(Math.max(t - arrival, 0), ram.length - 1)]; }

        double pastPeakCpu(int t, int win, double pct) {
            List<Double> xs = new ArrayList<>();
            for (int q = Math.max(arrival, t - win + 1); q <= t; q++) xs.add(cpuAt(q));
            return percentile(xs, pct);
        }
    }

    static class Scenario { PMSpec[] pms; List<VM> vms = new ArrayList<>(); int horizon; }

    static double percentile(List<Double> v, double p) {
        if (v.isEmpty()) return 0;
        List<Double> s = new ArrayList<>(v); Collections.sort(s);
        if (s.size() == 1) return s.get(0);
        double k = (s.size() - 1) * p / 100.0; int lo = (int) k, hi = Math.min(lo + 1, s.size() - 1);
        return s.get(lo) + (s.get(hi) - s.get(lo)) * (k - lo);
    }
    static double clamp01(double u) { return u < 0 ? 0 : (u > 1 ? 1 : u); }

    static class PM {
        final int id; final PMSpec s; boolean active;
        final Map<Integer, VM> vms = new LinkedHashMap<>();
        final ArrayDeque<Double> hist = new ArrayDeque<>(); final int histLen;
        int activeSteps, overSteps;
        PM(int id, PMSpec s, int histLen) { this.id = id; this.s = s; this.histLen = histLen; }
        double cpuUsed(int t) { double d = 0; for (VM v : vms.values()) d += v.cpuAt(t); return d; }
        double ramUsed(int t) { double d = 0; for (VM v : vms.values()) d += v.ramAt(t); return d; }
        double bwUsed() { double d = 0; for (VM v : vms.values()) d += v.bw; return d; }
        double stoUsed() { double d = 0; for (VM v : vms.values()) d += v.sto; return d; }
        double reqCpuSum() { double d = 0; for (VM v : vms.values()) d += v.reqCpu; return d; }
        double reqRamSum() { double d = 0; for (VM v : vms.values()) d += v.reqRam; return d; }
        double util(int t) { return cpuUsed(t) / s.cpu; }
        double power(double u) { return s.pIdle + (s.pMax - s.pIdle) * clamp01(u); }
        double peakUtil(double pct, double fallback) { return hist.isEmpty() ? fallback : percentile(new ArrayList<>(hist), pct); }
        void record(double u) { hist.addLast(u); if (hist.size() > histLen) hist.removeFirst(); }
    }

    static Scenario makeScenario(Cfg c, long seed) {
        Random r = new Random(seed); int H = c.horizon;
        Scenario s = new Scenario(); s.horizon = H; s.pms = new PMSpec[c.nPm];
        for (int i = 0; i < c.nPm; i++) {
            PMSpec p = new PMSpec();
            double a = r.nextDouble(), b = r.nextDouble(), d = r.nextDouble(), e = r.nextDouble();
            if (c.hetero) {
                p.cpu = c.pmCpu * (0.75 + 0.75 * a); p.ram = c.pmRam * (0.75 + 0.75 * b);
                p.pIdle = c.pIdle * (0.7 + 0.6 * d); p.pMax = p.pIdle + (c.pMax - c.pIdle) * (0.7 + 0.8 * e);
            } else { p.cpu = c.pmCpu; p.ram = c.pmRam; p.pIdle = c.pIdle; p.pMax = c.pMax; }
            p.bw = c.pmBw; p.sto = c.pmSto; p.migBw = 0.5 + 0.75 * r.nextDouble();
            s.pms[i] = p;
        }
        double[] CPUS = {1, 2, 2, 4, 4, 8};
        for (int id = 0; id < c.nVm; id++) {
            VM v = new VM(); v.id = id;
            v.arrival = (int) (Math.pow(r.nextDouble(), 1.5) * H * 0.5);
            int life = (int) (0.3 * H) + r.nextInt((int) (0.9 * H) - (int) (0.3 * H) + 1);
            v.departure = Math.min(H, v.arrival + life);
            int n = Math.max(1, v.departure - v.arrival);
            v.reqCpu = CPUS[r.nextInt(6)]; v.reqRam = v.reqCpu * (r.nextBoolean() ? 2 : 4);
            double base = 0.30 + 0.55 * r.nextDouble(), level = base, memLevel = 0.30 + 0.50 * r.nextDouble();
            v.cpu = new double[n]; v.ram = new double[n];
            for (int k = 0; k < n; k++) {
                level += 0.15 * (base - level) + r.nextGaussian() * 0.05;
                if (r.nextDouble() < 0.03) level += 0.2 + 0.3 * r.nextDouble();
                level = Math.min(Math.max(level, 0.02), 1.0);
                v.cpu[k] = level * v.reqCpu;
                v.ram[k] = Math.min(1.0, Math.max(0.05, memLevel + r.nextGaussian() * 0.02)) * v.reqRam;
            }
            v.bw = 0.02 + 0.28 * r.nextDouble(); v.sto = 20 + 180 * r.nextDouble();
            s.vms.add(v);
        }
        return s;
    }

    static double[] criteria(Sim sim, PM pm, VM vm, int t) {
        Cfg c = sim.cfg;
        double used = pm.active ? pm.cpuUsed(t) : 0, uBefore = used / pm.s.cpu, uAfter = (used + vm.cpuAt(t)) / pm.s.cpu;

        double pBefore = pm.active ? pm.power(uBefore) : c.pSleep;
        double c1 = (pm.power(uAfter) - pBefore) * c.dtH() + (pm.active ? 0 : c.eWake);

        double ramAfter = ((pm.active ? pm.ramUsed(t) : 0) + vm.ramAt(t)) / pm.s.ram;
        double c2 = (Math.abs((1 - uAfter) - (1 - ramAfter)) + c.epsU) / (uAfter + ramAfter);

        double c3 = (vm.ramAt(t) / Math.max(pm.s.migBw, c.minBeta)) * (uAfter / c.tHard);

        double c4 = uAfter;

        double uHat = pm.active ? pm.peakUtil(c.peakPct, uBefore) : 0;
        double dHat = vm.pastPeakCpu(t, c.histLen, c.peakPct) / pm.s.cpu;
        double c5 = Math.max(0, uHat + dHat - c.tUp) / (1 - c.tUp);
        return new double[]{c1, c2, c3, c4, c5};
    }

    static double[][] normalise(double[][] V) {
        int m = V.length; double[][] X = new double[m][NC];
        for (int j = 0; j < NC; j++) {
            double hi = -Double.MAX_VALUE, lo = Double.MAX_VALUE;
            for (double[] row : V) { hi = Math.max(hi, row[j]); lo = Math.min(lo, row[j]); }
            for (int k = 0; k < m; k++) X[k][j] = (hi - lo < 1e-12) ? 1.0 : (hi - V[k][j]) / (hi - lo);
        }
        return X;
    }

    static double[] scores(double[] w, double[][] X) {
        double[] S = new double[X.length];
        for (int k = 0; k < X.length; k++) for (int j = 0; j < NC; j++) S[k] += w[j] * X[k][j];
        return S;
    }

    static int argmaxTies(double[][] V, double[] S) {
        int best = 0;
        for (int k = 1; k < S.length; k++) {
            double ds = S[k] - S[best];
            boolean better = ds > 1e-12 || (Math.abs(ds) <= 1e-12 && (V[k][0] < V[best][0] - 1e-12
                    || (Math.abs(V[k][0] - V[best][0]) <= 1e-12 && V[k][3] < V[best][3] - 1e-12)));
            if (better) best = k;
        }
        return best;
    }

    interface Policy {
        String name();
        boolean sortArrivals();
        PM select(Sim sim, VM vm, List<PM> feas, int t, boolean migrating);
    }

    static class Decision { double[][] raw, norm; int chosen; boolean mig; int[] pmIds; int vmId, t; }

    static class WsmPolicy implements Policy {
        final double[] w; final String label; final boolean record; final List<Decision> log = new ArrayList<>();
        WsmPolicy(double[] w, String label, boolean record) { this.w = w.clone(); this.label = label; this.record = record; }
        public String name() { return label; }
        public boolean sortArrivals() { return false; }
        public PM select(Sim sim, VM vm, List<PM> feas, int t, boolean mig) {
            double[][] V = new double[feas.size()][];
            for (int k = 0; k < V.length; k++) V[k] = criteria(sim, feas.get(k), vm, t);
            double[][] X = normalise(V);
            double[] S = scores(w, X);
            int k = argmaxTies(V, S);
            if (record) {
                Decision d = new Decision(); d.raw = V; d.norm = X; d.chosen = k; d.mig = mig; d.vmId = vm.id; d.t = t;
                d.pmIds = new int[V.length]; for (int i = 0; i < V.length; i++) d.pmIds[i] = feas.get(i).id;
                log.add(d);
            }
            return feas.get(k);
        }
    }

    static class FirstFit implements Policy {
        public String name() { return "First-Fit"; }
        public boolean sortArrivals() { return false; }
        public PM select(Sim sim, VM vm, List<PM> feas, int t, boolean mig) { return feas.get(0); }
    }

    static class BestFitDecreasing implements Policy {
        public String name() { return "BFD"; }
        public boolean sortArrivals() { return true; }
        public PM select(Sim sim, VM vm, List<PM> feas, int t, boolean mig) {
            PM best = null; double bc = Double.MAX_VALUE;
            for (PM p : feas) { double c1 = criteria(sim, p, vm, t)[0]; if (c1 < bc) { bc = c1; best = p; } }
            return best;
        }
    }

    static class Result {
        double energy, slav, mig, over, rej, active, wakes; long ms;
        double[] vec() { return new double[]{energy, slav, mig, over, rej}; }
    }

    static class Sim {
        final Cfg cfg; final Scenario sc; final Policy pol; final PM[] pms;
        final Map<Integer, PM> host = new HashMap<>();
        final Map<Integer, List<VM>> arrivals = new HashMap<>(), departures = new HashMap<>();
        double energyWh; int nWake, nMig, nOver, nRej;
        boolean verbose = false;
        void log(int t, String msg) { System.out.printf("  [step %3d | %02d:%02d] %s%n", t, (int) (t * cfg.stepMin) / 60, (int) (t * cfg.stepMin) % 60, msg); }
        void rejectVm(VM vm, int t, boolean migration) {
            if (!migration) { nRej++; if (verbose) log(t, "REJECT   VM" + vm.id + " : no PM can host it"); }
        }

        Sim(Cfg cfg, Scenario sc, Policy pol) {
            this.cfg = cfg; this.sc = sc; this.pol = pol;
            pms = new PM[sc.pms.length];
            for (int i = 0; i < pms.length; i++) pms[i] = new PM(i, sc.pms[i], cfg.histLen);
            for (VM v : sc.vms) {
                arrivals.computeIfAbsent(v.arrival, k -> new ArrayList<>()).add(v);
                departures.computeIfAbsent(Math.min(v.departure, sc.horizon), k -> new ArrayList<>()).add(v);
            }
        }

        boolean fits(PM pm, VM vm, int t, double cap) {
            double uc = pm.active ? pm.cpuUsed(t) : 0;
            if (uc + vm.cpuAt(t) > cap * pm.s.cpu + 1e-9) return false;
            double ur = pm.active ? pm.ramUsed(t) : 0;
            if (ur + vm.ramAt(t) > pm.s.ram + 1e-9) return false;
            if (pm.bwUsed() + vm.bw > pm.s.bw || pm.stoUsed() + vm.sto > pm.s.sto) return false;
            if (cfg.gamma * (pm.reqCpuSum() + vm.reqCpu) > pm.s.cpu + 1e-9) return false;
            if (cfg.gamma * (pm.reqRamSum() + vm.reqRam) > pm.s.ram + 1e-9) return false;
            return true;
        }

        void wake(PM pm) { pm.active = true; nWake++; energyWh += cfg.eWake; }

        PM placeVm(VM vm, int t, boolean migration, PM src) {
            double cap = migration ? cfg.tUp : cfg.tHard;
            List<PM> feas = new ArrayList<>(), sleepers = new ArrayList<>();
            for (PM pm : pms) {
                if (pm == src || !fits(pm, vm, t, cap)) continue;
                (pm.active ? feas : sleepers).add(pm);
            }
            if (cfg.sleepersCompete) feas.addAll(sleepers);
            else if (feas.isEmpty()) {
                if (!sleepers.isEmpty()) {
                    PM best = null; double bc = Double.MAX_VALUE;
                    for (PM p : sleepers) { double c1 = criteria(this, p, vm, t)[0]; if (c1 < bc) { bc = c1; best = p; } }
                    feas.add(best);
                } else { rejectVm(vm, t, migration); return null; }
            }
            if (feas.isEmpty()) { rejectVm(vm, t, migration); return null; }
            PM chosen = pol.select(this, vm, feas, t, migration);
            if (!fits(chosen, vm, t, cap)) return null;
            if (!chosen.active) { if (verbose) log(t, "WAKE-UP  PM" + chosen.id + " switched ON (was asleep, costs wake-up energy)"); wake(chosen); }
            chosen.vms.put(vm.id, vm); host.put(vm.id, chosen);
            if (verbose) log(t, String.format("%-8s VM%-2d (asks %.0f cores, uses %.1f) -> PM%d   [PM%d now %.0f%% busy, %d VMs]", migration ? "MIGRATE" : "PLACE",
                    vm.id, vm.reqCpu, vm.cpuAt(t), chosen.id, chosen.id, 100 * chosen.util(t), chosen.vms.size()));
            return chosen;
        }

        VM victim(PM pm, int t) {
            double used = pm.cpuUsed(t); VM best = null;
            for (VM v : pm.vms.values())
                if ((used - v.cpuAt(t)) / pm.s.cpu <= cfg.tUp && (best == null || v.ramAt(t) < best.ramAt(t))) best = v;
            if (best != null) return best;
            for (VM v : pm.vms.values()) if (best == null || v.cpuAt(t) > best.cpuAt(t)) best = v;
            return best;
        }

        void handleOverload(PM pm, int t) {
            nOver++;
            if (verbose) log(t, String.format("OVERLOAD PM%d is %.0f%% busy (limit %.0f%%): one VM must move", pm.id, 100 * pm.util(t), 100 * cfg.tUp));
            VM v = victim(pm, t);
            pm.vms.remove(v.id);
            PM dest = placeVm(v, t, true, pm);
            if (dest == null) { pm.vms.put(v.id, v); host.put(v.id, pm); if (verbose) log(t, "         no PM can take VM" + v.id + " without overloading: it stays"); }
            else nMig++;
        }

        Result run() {
            long t0 = System.nanoTime(); int H = sc.horizon; double activeSum = 0;
            for (int t = 0; t < H; t++) {
                for (VM v : departures.getOrDefault(t, Collections.emptyList())) {
                    PM p = host.remove(v.id); if (p != null) { p.vms.remove(v.id); if (verbose) log(t, "LEAVE    VM" + v.id + " finished and left PM" + p.id); }
                }
                for (PM p : pms) if (p.active && p.vms.isEmpty()) { p.active = false; if (verbose) log(t, "SLEEP    PM" + p.id + " is empty -> goes to sleep (low power)"); }
                List<VM> arr = new ArrayList<>(arrivals.getOrDefault(t, Collections.emptyList()));
                final int tNow = t;
                if (pol.sortArrivals()) arr.sort((a, b) -> Double.compare(b.cpuAt(tNow), a.cpuAt(tNow)));
                for (VM v : arr) placeVm(v, t, false, null);
                for (PM p : pms) if (p.active && !p.vms.isEmpty() && p.util(t) > cfg.tUp) handleOverload(p, t);
                for (PM p : pms) {
                    if (p.active) {
                        double u = p.util(t);
                        energyWh += p.power(u) * cfg.dtH(); p.activeSteps++; if (u > cfg.tUp) p.overSteps++;
                        p.record(u); activeSum++;
                    } else energyWh += cfg.pSleep * cfg.dtH();
                }
                if (verbose && t % 6 == 0) {
                    StringBuilder sb = new StringBuilder();
                    for (PM p : pms) sb.append(p.active ? String.format("PM%d %3.0f%% (%d VMs)   ", p.id, 100 * p.util(t), p.vms.size()) : String.format("PM%d asleep         ", p.id));
                    System.out.printf("  ---- status at %02d:%02d : %s%n", (int) (t * cfg.stepMin) / 60, (int) (t * cfg.stepMin) % 60, sb);
                }
            }

            Result r = new Result(); r.energy = energyWh / 1000.0; r.mig = nMig; r.over = nOver; r.rej = nRej;
            r.active = activeSum / H; r.wakes = nWake;
            double s = 0; int n = 0;
            for (PM p : pms) if (p.activeSteps > 0) { s += (double) p.overSteps / p.activeSteps; n++; }
            r.slav = n == 0 ? 0 : s / n;
            r.ms = (System.nanoTime() - t0) / 1_000_000;
            return r;
        }

    }

    static Result simulate(Cfg c, Scenario sc, Policy p) { return new Sim(c, sc, p).run(); }

    static double[] repair(double[] z, double floor) {
        int n = z.length; double[] ex = new double[n]; double s = 0;
        for (int j = 0; j < n; j++) { ex[j] = Math.max(z[j] - floor, 0); s += ex[j]; }
        double[] w = new double[n];
        for (int j = 0; j < n; j++) w[j] = s <= 0 ? 1.0 / n : floor + (1 - n * floor) * ex[j] / s;
        return w;
    }
    static double[] equalWeights() { double[] w = new double[NC]; Arrays.fill(w, 1.0 / NC); return w; }
    static double[] randomSimplex(Random r) {
        double[] w = new double[NC]; double s = 0;
        for (int j = 0; j < NC; j++) { w[j] = -Math.log(1 - r.nextDouble()); s += w[j]; }
        for (int j = 0; j < NC; j++) w[j] /= s;
        return w;
    }

    static double[] entropyWeights(List<double[]> rows) {
        int n = rows.size(); double[] d = new double[NC]; double sumD = 0;
        for (int j = 0; j < NC; j++) {
            double tot = 0; for (double[] r : rows) tot += r[j];
            double e = 1.0;
            if (tot > 1e-12 && n > 1) {
                double acc = 0;
                for (double[] r : rows) { double p = r[j] / tot; if (p > 0) acc += p * Math.log(p); }
                e = -acc / Math.log(n);
            }
            d[j] = 1 - e; sumD += d[j];
        }
        double[] w = new double[NC];
        for (int j = 0; j < NC; j++) w[j] = sumD < 1e-12 ? 1.0 / NC : d[j] / sumD;
        return w;
    }
    static double ahpCR;

    static double[] ahpWeights(double[][] a) {
        double[] w = equalWeights();
        for (int it = 0; it < 300; it++) {
            double[] nw = new double[NC]; double s = 0;
            for (int i = 0; i < NC; i++) { for (int j = 0; j < NC; j++) nw[i] += a[i][j] * w[j]; s += nw[i]; }
            for (int i = 0; i < NC; i++) nw[i] /= s;
            w = nw;
        }
        double lambda = 0;
        for (int i = 0; i < NC; i++) { double aw = 0; for (int j = 0; j < NC; j++) aw += a[i][j] * w[j]; lambda += aw / w[i]; }
        lambda /= NC; ahpCR = ((lambda - NC) / (NC - 1)) / 1.12;
        return w;
    }

    static double[] referenceValues(Cfg c, List<Scenario> scs) {
        double[] m = new double[NC];
        for (Scenario s : scs) { double[] v = simulate(c, s, new FirstFit()).vec(); for (int j = 0; j < NC; j++) m[j] += v[j] / scs.size(); }
        for (int j = 0; j < NC; j++) m[j] = Math.max(m[j], c.refFloor[j]);
        return m;
    }
    static double fitnessOf(Cfg c, double[] metrics, double[] ref) {
        double F = 0; for (int j = 0; j < NC; j++) F += c.coef[j] * metrics[j] / ref[j];
        return F;
    }
    static class Evaluator {
        final Cfg c; final List<Scenario> scs; final double[] ref;
        Evaluator(Cfg c, List<Scenario> scs) { this.c = c; this.scs = scs; this.ref = referenceValues(c, scs); }

        double eval(double[] w) {
            double[] m = new double[NC];

            for (Scenario s : scs) { double[] v = simulate(c, s, new WsmPolicy(w, "t", false)).vec(); for (int j = 0; j < NC; j++) m[j] += v[j] / scs.size(); }

            return fitnessOf(c, m, ref);
        }

    }

    static double inertia(Cfg c, int t) {
        double f = (double) t / c.T, g = c.schedule.equals("sqrt") ? Math.sqrt(f) : (c.schedule.equals("quadratic") ? f * f : f);
        return c.wMax - (c.wMax - c.wMin) * g;
    }

    static class PsoResult { double[] best; double bestF; int iters, evals; double[] seedF; }

    static PsoResult pso(Cfg c, Evaluator ev, double[][] seeds, long rngSeed, boolean verbose) {
        Random rng = new Random(rngSeed); int n = c.n;
        double[][] X = new double[n][], V = new double[n][NC], P = new double[n][];
        double[] fP = new double[n];
        for (int i = 0; i < n; i++) {
            X[i] = repair(i < seeds.length ? seeds[i] : randomSimplex(rng), c.wFloor);
            P[i] = X[i].clone(); fP[i] = Double.POSITIVE_INFINITY;
        }
        double[] g = X[0].clone(); double fG = Double.POSITIVE_INFINITY; int gOwner = 0, stag = 0, t = 0, evals = 0; boolean restarted = false;
        PsoResult res = new PsoResult(); res.seedF = new double[seeds.length];
        while (t < c.T && stag < c.L) {
            double[] F = new double[n];
            for (int i = 0; i < n; i++) { F[i] = ev.eval(X[i]); evals++; if (t == 0 && i < seeds.length) res.seedF[i] = F[i]; }
            for (int i = 0; i < n; i++) if (F[i] < fP[i]) { fP[i] = F[i]; P[i] = X[i].clone(); }
            int cand = 0; for (int i = 1; i < n; i++) if (F[i] < F[cand]) cand = i;
            if (F[cand] < fG - c.epsImp) { fG = F[cand]; g = X[cand].clone(); gOwner = cand; stag = 0; restarted = false; }
            else stag++;
            if (verbose && (t % 10 == 0)) System.out.printf("  iter %3d  best F = %.4f  stag = %2d%n", t, fG, stag);
            double om = inertia(c, t);
            for (int i = 0; i < n; i++) {
                double[] nx = new double[NC];
                for (int d = 0; d < NC; d++) {
                    double v = om * V[i][d] + rng.nextDouble() * c.c1 * (P[i][d] - X[i][d]) + rng.nextDouble() * c.c2 * (g[d] - X[i][d]);
                    V[i][d] = Math.max(-c.vMax, Math.min(c.vMax, v)); nx[d] = X[i][d] + V[i][d];
                }
                X[i] = repair(nx, c.wFloor);
            }
            if (stag >= c.L / 2 && !restarted) {
                List<Integer> pool = new ArrayList<>();
                for (int i = seeds.length; i < n; i++) if (i != gOwner) pool.add(i);
                pool.sort((a, b) -> Double.compare(fP[b], fP[a]));
                int k = Math.max(1, (int) (c.restartFrac * n));
                for (int q = 0; q < Math.min(k, pool.size()); q++) {
                    int i = pool.get(q); X[i] = repair(randomSimplex(rng), c.wFloor); V[i] = new double[NC];
                    P[i] = X[i].clone(); fP[i] = Double.POSITIVE_INFINITY;
                }
                restarted = true;
            }
            t++;
        }
        res.best = g; res.bestF = fG; res.iters = t; res.evals = evals;
        return res;
    }

    static double mean(double[] a) { double s = 0; for (double v : a) s += v; return s / a.length; }
    static double sd(double[] a) { if (a.length < 2) return 0; double m = mean(a), s = 0; for (double v : a) s += (v - m) * (v - m); return Math.sqrt(s / (a.length - 1)); }
    static double tCrit(int df) {
        double[] t = {12.706, 4.303, 3.182, 2.776, 2.571, 2.447, 2.365, 2.306, 2.262, 2.228, 2.201, 2.179, 2.160, 2.145, 2.131,
                2.120, 2.110, 2.101, 2.093, 2.086, 2.080, 2.074, 2.069, 2.064, 2.060, 2.056, 2.052, 2.048, 2.045, 2.042};
        return df <= 30 ? t[Math.max(df, 1) - 1] : (df <= 60 ? 2.0 : 1.96);
    }

    static double[] pairedCI(double[] x, double[] y) {
        int n = x.length; double[] d = new double[n]; for (int i = 0; i < n; i++) d[i] = x[i] - y[i];
        double m = mean(d), se = sd(d) / Math.sqrt(n), t = tCrit(n - 1);
        return new double[]{m, m - t * se, m + t * se};
    }
    static double[] ranks(double[] a) {
        int n = a.length; Integer[] idx = new Integer[n]; for (int i = 0; i < n; i++) idx[i] = i;
        Arrays.sort(idx, (p, q) -> Double.compare(a[p], a[q])); double[] r = new double[n];
        for (int i = 0; i < n; ) { int j = i; while (j + 1 < n && a[idx[j + 1]] == a[idx[i]]) j++; for (int k = i; k <= j; k++) r[idx[k]] = (i + j) / 2.0 + 1; i = j + 1; }
        return r;
    }
    static double spearman(double[] a, double[] b) {
        double[] ra = ranks(a), rb = ranks(b); double ma = mean(ra), mb = mean(rb), sab = 0, saa = 0, sbb = 0;
        for (int i = 0; i < ra.length; i++) { sab += (ra[i] - ma) * (rb[i] - mb); saa += (ra[i] - ma) * (ra[i] - ma); sbb += (rb[i] - mb) * (rb[i] - mb); }
        if (saa < 1e-12 || sbb < 1e-12) return (saa < 1e-12 && sbb < 1e-12) ? 1.0 : 0.0;
        return sab / Math.sqrt(saa * sbb);
    }

    static double[] sensitivity(Cfg c, double[] w, List<Decision> log) {
        int same = 0, tot = 0; double rho = 0;
        for (Decision d : log) {
            if (d.norm.length < 2) continue;
            double[] base = scores(w, d.norm); int top = argmaxTies(d.raw, base);
            for (int j = 0; j < NC; j++) for (int sg = -1; sg <= 1; sg += 2) {
                double[] w2 = w.clone(); w2[j] *= 1 + 0.1 * sg; w2 = repair(w2, c.wFloor);
                double[] s2 = scores(w2, d.norm); tot++; if (argmaxTies(d.raw, s2) == top) same++; rho += spearman(base, s2);
            }
        }
        return new double[]{tot == 0 ? 1 : (double) same / tot, tot == 0 ? 1 : rho / tot, tot};
    }

    static class TraceVm { double reqCpu, reqRam, bw; double[] cpu, ram; }
    static int col(String[] h, String key) { for (int i = 0; i < h.length; i++) if (h[i].toLowerCase().contains(key)) return i; return -1; }
    static double num(String[] f, int i) { if (i < 0 || i >= f.length) return Double.NaN; try { return Double.parseDouble(f[i].trim()); } catch (Exception e) { return Double.NaN; } }

    static TraceVm parseTraceFile(List<String> lines, int maxSteps) {
        if (lines.size() < 2) return null;
        String[] h = lines.get(0).split(";");
        int iCores = col(h, "cpu cores"), iCap = col(h, "cpu capacity provisioned"), iUse = col(h, "cpu usage [mhz]"), iPct = col(h, "cpu usage [%]"),
                iMcap = col(h, "memory capacity provisioned"), iMuse = col(h, "memory usage"), iRx = col(h, "network received"), iTx = col(h, "network transmitted");
        List<Double> cpu = new ArrayList<>(), ram = new ArrayList<>(); double cores = 0, cap = 0, memCapKb = 0, net = 0; int nn = 0;
        for (int i = 1; i < lines.size() && cpu.size() < maxSteps; i++) {
            String[] f = lines.get(i).split(";");
            double co = num(f, iCores), ca = num(f, iCap), use = num(f, iUse), pct = num(f, iPct), mc = num(f, iMcap), mu = num(f, iMuse), rx = num(f, iRx), tx = num(f, iTx);
            if (Double.isNaN(co) || Double.isNaN(ca) || co <= 0 || ca <= 0) continue;
            if (Double.isNaN(use)) { if (Double.isNaN(pct)) continue; use = pct / 100.0 * ca; }
            cores = co; cap = ca; if (!Double.isNaN(mc)) memCapKb = mc;
            cpu.add(use / (ca / co));
            ram.add((Double.isNaN(mu) ? 0.5 * memCapKb : mu) / 1024.0 / 1024.0);
            net += (Double.isNaN(rx) ? 0 : rx) + (Double.isNaN(tx) ? 0 : tx); nn++;
        }
        if (cpu.isEmpty() || memCapKb <= 0) return null;
        TraceVm t = new TraceVm(); t.reqCpu = cores; t.reqRam = memCapKb / 1024.0 / 1024.0; t.bw = Math.max(0.01, net / nn * 8 / 1e6);
        t.cpu = cpu.stream().mapToDouble(Double::doubleValue).toArray(); t.ram = ram.stream().mapToDouble(Double::doubleValue).toArray();
        return t;
    }
    static List<TraceVm> loadTraceDir(Path dir, int maxSteps) throws IOException {
        List<TraceVm> out = new ArrayList<>();
        try (java.util.stream.Stream<Path> st = Files.walk(dir)) {
            List<Path> files = new ArrayList<>(); st.filter(p -> Files.isRegularFile(p)).forEach(files::add); Collections.sort(files);
            for (Path f : files) { try { TraceVm t = parseTraceFile(Files.readAllLines(f), maxSteps); if (t != null) out.add(t); } catch (IOException | RuntimeException e) {  } }
        }
        return out;
    }

    static Scenario traceScenario(Cfg c, List<TraceVm> pool, long seed) {
        Random r = new Random(seed); Scenario s = makeScenario(withVms(c, 0), seed); s.vms.clear();
        List<TraceVm> sh = new ArrayList<>(); for (TraceVm t : pool) if (c.gamma * t.reqCpu <= c.pmCpu && c.gamma * t.reqRam <= c.pmRam) sh.add(t);
        Collections.shuffle(sh, r);
        for (int j = 0; j < c.nVm && !sh.isEmpty(); j++) {
            TraceVm t = sh.get(j % sh.size()); VM v = new VM(); v.id = j;
            v.arrival = r.nextInt(Math.max(1, c.horizon / 3)); v.departure = Math.min(c.horizon, v.arrival + t.cpu.length);
            v.reqCpu = t.reqCpu; v.reqRam = t.reqRam; v.bw = t.bw; v.sto = 20; v.cpu = t.cpu; v.ram = t.ram; s.vms.add(v);
        }
        return s;
    }
    static Cfg withVms(Cfg c, int n) { Cfg d = copy(c); d.nVm = n; return d; }
    static Cfg copy(Cfg c) {
        Cfg d = new Cfg(); d.nPm = c.nPm; d.nVm = c.nVm; d.horizon = c.horizon; d.hetero = c.hetero; d.pmCpu = c.pmCpu; d.pmRam = c.pmRam; d.pmBw = c.pmBw;
        d.pmSto = c.pmSto; d.pIdle = c.pIdle; d.pMax = c.pMax; d.pSleep = c.pSleep; d.eWake = c.eWake; d.stepMin = c.stepMin; d.tHard = c.tHard; d.tUp = c.tUp;
        d.gamma = c.gamma; d.peakPct = c.peakPct; d.histLen = c.histLen; d.wFloor = c.wFloor; d.sleepersCompete = c.sleepersCompete; return d;
    }

    static int failures = 0;
    static void check(String name, boolean ok) { System.out.println((ok ? "  PASS  " : "  FAIL  ") + name); if (!ok) failures++; }

    static VM constVm(int id, double cpu, double ram, double reqCpu, double reqRam, int n) {
        VM v = new VM(); v.id = id; v.arrival = 0; v.departure = n; v.reqCpu = reqCpu; v.reqRam = reqRam; v.bw = 0.01; v.sto = 1;
        v.cpu = new double[n]; v.ram = new double[n]; Arrays.fill(v.cpu, cpu); Arrays.fill(v.ram, ram); return v;
    }
    static PMSpec spec(Cfg c, double migBw) {
        PMSpec p = new PMSpec(); p.cpu = c.pmCpu; p.ram = c.pmRam; p.bw = c.pmBw; p.sto = c.pmSto; p.migBw = migBw; p.pIdle = c.pIdle; p.pMax = c.pMax; return p;
    }
    static boolean near(double a, double b, double tol) { return Math.abs(a - b) <= tol; }

    static void runTests() {
        System.out.println("=== UNIT TESTS ===");
        Cfg c = new Cfg();

        Cfg e = new Cfg(); e.stepMin = 60;
        Scenario ex = new Scenario(); ex.horizon = 10; ex.pms = new PMSpec[]{spec(e, 1.0), spec(e, 0.5), spec(e, 1.0)};
        Sim sx = new Sim(e, ex, new FirstFit());
        sx.pms[0].active = true; sx.pms[1].active = true;
        sx.pms[0].vms.put(1, constVm(1, 8, 24, 12, 40, 10)); sx.pms[1].vms.put(2, constVm(2, 12, 40, 13, 40, 10));
        VM nv = constVm(9, 2, 4, 4, 8, 10);
        double[][] exp = {{12.5, 0.17647, 2.7778, 0.625}, {12.5, 0.12, 7.7778, 0.875}, {122.5, 0.33333, 0.5556, 0.125}};
        boolean ok = true;
        for (int k = 0; k < 3; k++) { double[] row = criteria(sx, sx.pms[k], nv, 0); for (int j = 0; j < 4; j++) ok &= near(row[j], exp[k][j], 1e-3); }
        check("criteria C1-C4 reproduce the worked example (marginal energy, wastage, migration, overload)", ok);
        double[][] Vex = {{12.5, 0.17647, 2.7778, 0.625, 0}, {12.5, 0.12, 7.7778, 0.875, 0.75}, {122.5, 0.33333, 0.5556, 0.125, 0}};
        double[] S1 = scores(new double[]{0.30, 0.15, 0.10, 0.20, 0.25}, normalise(Vex)), S2 = scores(new double[]{0.05, 0.05, 0.10, 0.60, 0.20}, normalise(Vex));
        check("WSM scores reproduce the worked example (0.796/0.45/0.55 and 0.556/0.10/0.90)",
                near(S1[0], 0.796, 1e-3) && near(S1[1], 0.45, 1e-3) && near(S1[2], 0.55, 1e-3) && near(S2[0], 0.556, 1e-3) && near(S2[1], 0.10, 1e-3) && near(S2[2], 0.90, 1e-3));
        boolean fitsBefore = sx.fits(sx.pms[1], nv, 0, c.tHard);
        sx.pms[1].vms.put(2, constVm(2, 12, 40, 18, 40, 10));
        check("hard filter: guaranteed share gamma*(requested) <= capacity is enforced", fitsBefore && !sx.fits(sx.pms[1], nv, 0, c.tHard));

        double[] r = repair(new double[]{0.40, 0.02, 0.30, 0.10, 0.18}, 0.05);
        check("repair: reproduces the document example and keeps sum = 1",
                near(r[0], 0.3865, 1e-3) && near(r[1], 0.05, 1e-9) && near(r[2], 0.2904, 1e-3) && near(r[3], 0.0981, 1e-3) && near(r[4], 0.175, 1e-3) && near(mean(r) * 5, 1, 1e-9));
        Random rg = new Random(7); boolean ok2 = true;
        for (int i = 0; i < 2000; i++) {
            double[] w = new double[NC]; for (int j = 0; j < NC; j++) w[j] = rg.nextDouble() * 2 - 0.5;
            double[] a = repair(w, 0.05), b = repair(a, 0.05); double s = 0;
            for (int j = 0; j < NC; j++) { ok2 &= a[j] >= 0.05 - 1e-12 && near(a[j], b[j], 1e-9); s += a[j]; }
            ok2 &= near(s, 1, 1e-9);
        }
        check("repair: 2000 random vectors valid (floor, sum 1) and idempotent", ok2);
        double[][] nm = normalise(new double[][]{{1, 5, 3, 2, 7}, {3, 5, 3, 4, 7}, {2, 5, 3, 6, 7}});
        check("normalise: cost formula and tie column = 1", near(nm[0][0], 1, 1e-12) && near(nm[1][0], 0, 1e-12) && near(nm[2][0], 0.5, 1e-12) && nm[0][1] == 1 && nm[2][2] == 1);
        List<double[]> rows = new ArrayList<>(); for (int i = 0; i < 50; i++) rows.add(new double[]{1 + rg.nextDouble() * 10, 5, 0, 1 + rg.nextDouble(), 2});
        double[] ew = entropyWeights(rows); double es = 0; for (double v : ew) es += v;
        check("entropy: sums to 1 and constant columns get weight 0", near(es, 1, 1e-9) && ew[1] < 1e-9 && ew[2] < 1e-9 && ew[4] < 1e-9);
        double[] aw = ahpWeights(c.ahp); double as = 0; for (double v : aw) as += v;
        check(String.format("AHP: sums to 1 and consistency ratio < 0.10 (CR = %.4f)", ahpCR), near(as, 1, 1e-9) && ahpCR < 0.10);

        Scenario sc = makeScenario(c, 11);
        PM pm0 = new Sim(c, sc, new FirstFit()).pms[0];
        VM pv = sc.vms.get(0); int t0 = pv.arrival + 5;
        Sim sim0 = new Sim(c, sc, new FirstFit()); sim0.pms[0].active = true;
        double[] before = criteria(sim0, sim0.pms[0], pv, t0).clone();
        double[] saved = pv.cpu.clone(); for (int q = 6; q < pv.cpu.length; q++) pv.cpu[q] = pv.reqCpu;
        double[] after = criteria(sim0, sim0.pms[0], pv, t0);
        pv.cpu = saved;
        check("criteria use no future data (changing later demand does not change any criterion)", Arrays.equals(before, after));

        Map<String, Policy> pols = new LinkedHashMap<>();
        pols.put("First-Fit", new FirstFit()); pols.put("BFD", new BestFitDecreasing()); pols.put("WSM-Equal", new WsmPolicy(equalWeights(), "e", false));
        for (Map.Entry<String, Policy> en : pols.entrySet()) {
            Sim s = new Sim(c, sc, en.getValue()); Result res = s.run();
            Set<Integer> seen = new HashSet<>(); boolean inv = true; int hosted = 0;
            for (PM p : s.pms) { for (int vid : p.vms.keySet()) { inv &= seen.add(vid); hosted++; } inv &= p.active || p.vms.isEmpty(); }
            long expectArr = sc.vms.size();
            inv &= res.rej <= expectArr && res.energy > 0 && res.active <= c.nPm;
            check("simulator invariants (" + en.getKey() + "): no VM duplicated, sleeping PMs empty, counts sane", inv);
        }

        Scenario one = new Scenario(); one.horizon = 30; one.pms = new PMSpec[]{spec(c, 1.0), spec(c, 1.0)};
        VM short1 = constVm(0, 2, 4, 2, 4, 10); one.vms.add(short1);
        Result ro = simulate(c, one, new FirstFit());
        check("departure: PM wakes once, sleeps after the VM leaves (active about 10/30 of the time)", ro.wakes == 1 && near(ro.active, 10.0 / 30, 0.04));

        Sim sm = new Sim(c, sc, new WsmPolicy(equalWeights(), "e", false));
        VM huge = constVm(98, 17, 20, 4, 8, sc.horizon);
        check("arrival that fits nowhere counts exactly one rejection", sm.placeVm(huge, 0, false, null) == null && sm.nRej == 1);
        Sim sm2 = new Sim(c, sc, new WsmPolicy(equalWeights(), "e", false));
        VM big = constVm(99, 14, 20, 4, 8, sc.horizon);
        check("migration that fits nowhere is NOT a rejection and not a migration", sm2.placeVm(big, 0, true, sm2.pms[0]) == null && sm2.nRej == 0 && sm2.nMig == 0);
        Sim sm3 = new Sim(c, sc, new FirstFit()); sm3.pms[1].active = true; sm3.pms[1].vms.put(50, constVm(50, 12.5, 4, 4, 8, sc.horizon));
        check("migration cap: a PM at 0.78 utilisation accepts +1 core as an arrival (cap 0.90) but not as a migration (cap 0.80)",
                !sm3.fits(sm3.pms[1], constVm(51, 1.0, 1, 1, 1, sc.horizon), 0, c.tUp) && sm3.fits(sm3.pms[1], constVm(51, 1.0, 1, 1, 1, sc.horizon), 0, c.tHard));

        Cfg q = new Cfg(); q.horizon = 96; q.nVm = 30; q.nPm = 10;
        List<Scenario> trn = Arrays.asList(makeScenario(q, 21), makeScenario(q, 22));
        Evaluator ev = new Evaluator(q, trn);
        check("fitness is deterministic", ev.eval(equalWeights()) == ev.eval(equalWeights()));
        double[] ffm = new double[NC]; for (Scenario s : trn) { double[] v = simulate(q, s, new FirstFit()).vec(); for (int j = 0; j < NC; j++) ffm[j] += v[j] / 2; }
        check("First-Fit divided by its own reference equals 1 on energy", near(ffm[0] / ev.ref[0], 1.0, 1e-9));
        q.n = 8; q.T = 6; q.L = 4;
        PsoResult pr = pso(q, ev, new double[][]{equalWeights(), randomSimplex(new Random(3)), aw}, 99, false);
        double minSeed = Math.min(pr.seedF[0], Math.min(pr.seedF[1], pr.seedF[2])); double bs = 0; boolean fl = true;
        for (double v : pr.best) { bs += v; fl &= v >= q.wFloor - 1e-12; }
        check(String.format("PSO: best F (%.4f) <= best seed F (%.4f)", pr.bestF, minSeed), pr.bestF <= minSeed + 1e-12);
        check("PSO: returned weights sum to 1 and respect the floor", near(bs, 1, 1e-9) && fl);

        check("stats: sample SD = 2.138, t(df=29) = 2.045, paired CI of constant difference", near(sd(new double[]{2, 4, 4, 4, 5, 5, 7, 9}), 2.13809, 1e-4) && tCrit(29) == 2.045
                && near(pairedCI(new double[]{1, 2, 3, 4}, new double[]{2, 3, 4, 5})[0], -1, 1e-12));
        check("spearman: identical = 1, reversed = -1", near(spearman(new double[]{1, 2, 3, 4}, new double[]{1, 2, 3, 4}), 1, 1e-9) && near(spearman(new double[]{1, 2, 3, 4}, new double[]{4, 3, 2, 1}), -1, 1e-9));
        List<String> csv = new ArrayList<>();
        csv.add("Timestamp [ms];CPU cores;CPU capacity provisioned [MHZ];CPU usage [MHZ];CPU usage [%];Memory capacity provisioned [KB];Memory usage [KB];Disk read throughput [KB/s];Disk write throughput [KB/s];Network received throughput [KB/s];Network transmitted throughput [KB/s]");
        for (int i = 0; i < 20; i++) csv.add((300000 * i) + ";4;10400;" + (2600 + 100 * i) + ";" + (25 + i) + ";8388608;2097152;0;0;" + (100 + i) + ";" + (50 + i));
        TraceVm tv = parseTraceFile(csv, 288);
        check("trace loader: Bitbrains-style file (cores, GB, CPU in cores, one row = one step)",
                tv != null && tv.reqCpu == 4 && near(tv.reqRam, 8.0, 1e-9) && tv.cpu.length == 20 && near(tv.cpu[0], 1.0, 1e-9) && near(tv.ram[0], 2.0, 1e-9));
        check("trace loader: garbage file returns null instead of crashing", parseTraceFile(Arrays.asList("a;b", "x;y"), 10) == null);
        System.out.println(failures == 0 ? "All tests passed.\n" : failures + " TEST(S) FAILED\n");
    }

    static String pm2(double[] a, double scale) { double[] b = a.clone(); for (int i = 0; i < b.length; i++) b[i] *= scale; return String.format("%.2f+/-%.2f", mean(b), sd(b)); }
    static String fmt(double[] w) { StringBuilder sb = new StringBuilder(); for (int j = 0; j < NC; j++) sb.append(String.format("%s=%.3f ", CRIT[j], w[j])); return sb.toString().trim(); }

    static double valF(Cfg c, List<Scenario> val, double[] w, double[] ref) {
        double[] m = new double[NC];
        for (Scenario s : val) { double[] v = simulate(c, s, new WsmPolicy(w, "v", false)).vec(); for (int j = 0; j < NC; j++) m[j] += v[j] / val.size(); }
        return fitnessOf(c, m, ref);
    }

    static void experiment(Cfg c, String trace) throws IOException {

        List<Scenario> train = new ArrayList<>(), val = new ArrayList<>(), test = new ArrayList<>();
        if (trace == null) {
            for (int i = 0; i < c.nTrain; i++) train.add(makeScenario(c, c.seed * 1000 + i));
            for (int i = 0; i < c.nVal; i++) val.add(makeScenario(c, c.seed * 1000 + 500 + i));
            for (int i = 0; i < c.nTest; i++) test.add(makeScenario(c, 777000 + i));
        } else {
            List<TraceVm> pool = loadTraceDir(Paths.get(trace), c.horizon);
            if (pool.size() < 6) { System.out.println("Not enough usable trace files in " + trace); return; }
            Collections.shuffle(pool, new Random(1));
            int th = pool.size() / 3;
            List<TraceVm> a = pool.subList(0, th), v = pool.subList(th, 2 * th), b = pool.subList(2 * th, pool.size());
            for (int i = 0; i < c.nTrain; i++) train.add(traceScenario(c, a, c.seed * 1000 + i));
            for (int i = 0; i < c.nVal; i++) val.add(traceScenario(c, v, c.seed * 1000 + 500 + i));
            for (int i = 0; i < c.nTest; i++) test.add(traceScenario(c, b, 777000 + i));
            System.out.println("Loaded " + pool.size() + " VM traces");
        }
        System.out.printf("%n########## %d PMs (%s), %d VMs, %d steps | train=%d val=%d test=%d | PSO n=%d T=%d L=%d runs=%d | coef=%s | %s%n",
                c.nPm, c.hetero ? "heterogeneous" : "identical", c.nVm, c.horizon, train.size(), val.size(), test.size(), c.n, c.T, c.L, c.runs,
                Arrays.toString(c.coef), trace == null ? "synthetic" : "trace");

        Evaluator ev = new Evaluator(c, train);

        double[] wEq = equalWeights(), wAhp = repair(ahpWeights(c.ahp), c.wFloor);
        List<double[]> rows = new ArrayList<>();
        for (Scenario s : train) { WsmPolicy rec = new WsmPolicy(wEq, "probe", true); simulate(c, s, rec); for (Decision d : rec.log) if (!d.mig) rows.addAll(Arrays.asList(d.raw)); }
        double[] wEn = repair(entropyWeights(rows), c.wFloor);

        PsoResult best = null; List<PsoResult> all = new ArrayList<>(); long t0 = System.currentTimeMillis();
        for (int k = 0; k < c.runs; k++) {
            PsoResult pr = pso(c, ev, new double[][]{wEq, wEn, wAhp}, c.seed + k, false);
            all.add(pr); if (best == null || pr.bestF < best.bestF) best = pr;
        }
        double psoSecs = (System.currentTimeMillis() - t0) / 1000.0;
        final double[] wStar = best.best;

        List<String> cn = new ArrayList<>(Arrays.asList("Equal", "Entropy", "AHP")); List<double[]> cw = new ArrayList<>(Arrays.asList(wEq, wEn, wAhp));
        for (int k = 0; k < all.size(); k++) { cn.add("PSO run " + (k + 1)); cw.add(all.get(k).best); }
        System.out.println("\nWEIGHT CANDIDATES (train F = PSO objective, validation F = used to choose; lower is better)");
        double bestV = Double.MAX_VALUE; int sel = 0;
        for (int i = 0; i < cn.size(); i++) {
            double vf = valF(c, val, cw.get(i), ev.ref), tf = ev.eval(cw.get(i));
            System.out.printf("  %-10s %s | train F %.4f | validation F %.4f%n", cn.get(i), fmt(cw.get(i)), tf, vf);
            if (i == 0 || vf < bestV - 1e-3) { bestV = vf; sel = i; }
        }
        final double[] wFinal = cw.get(sel);
        System.out.printf("SELECTED: %s   (AHP consistency ratio %.4f; PSO total %.1f s, %d iterations in best run)%n", cn.get(sel), ahpCR, psoSecs, best.iters);

        List<Policy> pols = new ArrayList<>(Arrays.asList(new FirstFit(), new BestFitDecreasing(),
                new WsmPolicy(wEq, "WSM-Equal", false), new WsmPolicy(wEn, "WSM-Entropy", false), new WsmPolicy(wAhp, "WSM-AHP", false),
                new WsmPolicy(wStar, "PSO-WSM", false), new WsmPolicy(wFinal, "FINAL", false)));
        int M = pols.size(), n = test.size(); int ip = M - 1;
        double[][][] x = new double[M][NC + 3][n];
        double[] tref = new double[NC];
        for (Scenario s : test) { double[] v = simulate(c, s, new FirstFit()).vec(); for (int j = 0; j < NC; j++) tref[j] += v[j] / n; }
        for (int j = 0; j < NC; j++) tref[j] = Math.max(tref[j], c.refFloor[j]);
        double[][] F = new double[M][n];
        for (int m = 0; m < M; m++) for (int i = 0; i < n; i++) {
            Result r = simulate(c, test.get(i), pols.get(m));
            double[] v = r.vec(); for (int j = 0; j < NC; j++) x[m][j][i] = v[j];
            x[m][5][i] = r.active; x[m][6][i] = r.ms; F[m][i] = fitnessOf(c, v, tref); x[m][7][i] = F[m][i];
        }

        System.out.printf("%nHELD-OUT TEST, mean +/- SD over %d scenarios (F: lower is better, reference = mean First-Fit)%n", n);
        System.out.printf("%-12s %-12s %-14s %-12s %-14s %-12s %-10s %-9s %-14s%n", "Method", "ActivePM", "Energy kWh", "SLAV %", "Migrations", "Overloads", "Rejected", "ms/run", "F");
        for (int m = 0; m < M; m++)
            System.out.printf("%-12s %-12s %-14s %-12s %-14s %-12s %-10s %-9.1f %-14s%n", pols.get(m).name(), pm2(x[m][5], 1), pm2(x[m][0], 1), pm2(x[m][1], 100),
                    pm2(x[m][2], 1), pm2(x[m][3], 1), pm2(x[m][4], 1), mean(x[m][6]), String.format("%.3f+/-%.3f", mean(F[m]), sd(F[m])));
        System.out.printf("%nPAIRED DIFFERENCE (FINAL = %s, minus other), 95%% CI of F; negative = FINAL better; * = CI excludes 0%n", cn.get(sel));
        for (int m = 0; m < ip; m++) {
            double[] d = pairedCI(F[ip], F[m]); int wins = 0; for (int i = 0; i < n; i++) if (F[ip][i] < F[m][i] - 1e-12) wins++;
            String v = Math.abs(d[0]) < 1e-12 && sd(F[ip]) >= 0 && Arrays.equals(F[ip], F[m]) ? "identical weights" : (d[2] < 0 ? "FINAL BETTER" : (d[1] > 0 ? "FINAL WORSE" : "no significant difference"));
            String extra = ""; String[] nm = {"Energy", "SLAV", "Migr", "Overl", "Rej"};
            for (int j : new int[]{0, 2, 4}) { double[] dj = pairedCI(x[ip][j], x[m][j]); extra += String.format("%s %+.2f%s  ", nm[j], dj[0], (dj[1] > 0 || dj[2] < 0) ? "*" : ""); }
            System.out.printf("  vs %-12s dF = %+.4f [%+.4f, %+.4f]  wins %2d/%d  -> %s%n       %s%n", pols.get(m).name(), d[0], d[1], d[2], wins, n, v, extra);
        }
        System.out.println("\nPSO RUNS on the test set (is PSO's gain over Equal / AHP stable across random seeds?)");
        for (int k = 0; k < all.size(); k++) {
            double[] w = all.get(k).best; double[] Fk = new double[n];
            for (int i = 0; i < n; i++) Fk[i] = fitnessOf(c, simulate(c, test.get(i), new WsmPolicy(w, "r", false)).vec(), tref);
            double[] de = pairedCI(Fk, F[2]), da = pairedCI(Fk, F[4]);
            System.out.printf("  run %d: dF vs Equal = %+.4f [%+.4f, %+.4f] | vs AHP = %+.4f [%+.4f, %+.4f]%n", k + 1, de[0], de[1], de[2], da[0], da[1], da[2]);
        }

        WsmPolicy rec = new WsmPolicy(wFinal, "FINAL", true); simulate(c, test.get(0), rec);
        double[] sens = sensitivity(c, wFinal, rec.log);
        System.out.printf("%nSENSITIVITY of FINAL (+/-10%% per weight, %d comparisons): top-1 retention = %.1f%%, mean Spearman rho = %.3f%n", (int) sens[2], 100 * sens[0], sens[1]);
        System.out.println("\nEXPLANATION: contribution table z_kj = w_j * x'_kj of two placements (chosen PM marked *)");
        int shown = 0, minCand = 3;
        for (Decision d : rec.log) if (d.norm.length >= 4) { minCand = 4; break; }
        for (Decision d : rec.log) {
            if (d.norm.length < minCand || shown >= 2) continue; shown++;
            System.out.printf("  step %d, VM %d (%s), %d candidates%n", d.t, d.vmId, d.mig ? "migration" : "arrival", d.norm.length);
            System.out.printf("    %-8s", "PM"); for (String cnm : CRIT) System.out.printf("%10s", cnm); System.out.printf("%10s%n", "S_k");
            for (int k = 0; k < Math.min(4, d.norm.length); k++) {
                System.out.printf("    %-8s", (k == d.chosen ? "*" : "") + "PM" + d.pmIds[k]); double sc = 0;
                for (int j = 0; j < NC; j++) { double z = wFinal[j] * d.norm[k][j]; sc += z; System.out.printf("%10.4f", z); }
                System.out.printf("%10.4f%n", sc);
            }
        }
    }

    static boolean DEMO = false;
    static void demo(Cfg base) {
        Cfg c = copy(base); c.nPm = 5; c.nVm = 14; c.horizon = 72; c.pmCpu = 8; c.pmRam = 32;
        Scenario sc = makeScenario(c, base.seed);
        System.out.println("\nDEMO: " + c.nPm + " servers (PMs, " + (int) c.pmCpu + " CPU cores and " + (int) c.pmRam + " GB each), " + c.nVm + " VMs, 6 simulated hours (72 steps of 5 minutes).");
        System.out.println("Everything below happens inside the program's memory: PM and VM are Java objects, nothing real is started.\n");
        System.out.println("The VMs that will arrive (arrival step, leaving step, cores asked):");
        for (VM v : sc.vms) System.out.printf("  VM%-2d arrives at step %2d, leaves at step %2d, asks for %.0f cores and %.0f GB%n", v.id, v.arrival, v.departure, v.reqCpu, v.reqRam);
        System.out.println("\nSIMULATION LOG (WSM with equal weights):");
        Sim sim = new Sim(c, sc, new WsmPolicy(equalWeights(), "WSM-Equal", false));
        sim.verbose = true;
        Result r = sim.run();
        System.out.printf("%nSUMMARY: energy %.2f kWh | placed %d VMs | rejected %.0f | overloads %.0f | migrations %.0f | PM wake-ups %.0f | average active PMs %.2f of %d%n",
                r.energy, sc.vms.size() - (int) r.rej, r.rej, r.over, r.mig, r.wakes, r.active, c.nPm);
    }

    public static void main(String[] args) throws Exception {
        runTests();
        if (failures > 0) System.exit(1);
        if (args.length > 0 && args[0].equals("test")) return;
        Cfg c = new Cfg(); String trace = null;
        for (String a : args) {
            int i = a.indexOf('='); if (i <= 0) continue; String k = a.substring(0, i), v = a.substring(i + 1);
            switch (k) {
                case "pms": c.nPm = Integer.parseInt(v); break;
                case "vms": c.nVm = Integer.parseInt(v); break;
                case "ntrain": c.nTrain = Integer.parseInt(v); break;
                case "nval": c.nVal = Integer.parseInt(v); break;
                case "ntest": c.nTest = Integer.parseInt(v); break;
                case "coef": { String[] p = v.split(","); for (int j = 0; j < NC; j++) c.coef[j] = Double.parseDouble(p[j]); break; }
                case "runs": c.runs = Integer.parseInt(v); break;
                case "seed": c.seed = Long.parseLong(v); break;
                case "hetero": c.hetero = v.equals("1"); break;
                case "schedule": c.schedule = v; break;
                case "trace": trace = v; break;
                case "demo": DEMO = v.equals("1"); break;
                case "quick": if (v.equals("1")) { c.n = 10; c.T = 20; c.L = 8; c.runs = 1; } break;
                default: System.out.println("Unknown option: " + k);
            }
        }
        if (DEMO) { demo(c); return; }
        experiment(c, trace);
    }
}
