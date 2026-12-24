import java.util.*;
/** Discrete-event model of LOCAL dispatch: FIFO queue, W workers, one deadline, interrupted at the deadline. Times in ms. */
class Sim {
    static final int N = 31;
    static class Hist {
        double[] s = new double[N]; int count; double median, fastest, lastStart = -1e18; boolean probing;
        void add(double v) { s[count % N] = v; count = count + 1 == 2*N ? N : count + 1; double[] a = Arrays.copyOf(s, Math.min(count, N)); Arrays.sort(a); median = a[a.length/2]; fastest = a[0]; }
        int size() { return Math.min(count, N); }
        int fit(double waited, double T, double margin) { int f = 0; for (int i = 0; i < size(); i++) if (s[i] + Math.min(s[i]*margin, waited) <= T - waited) f++; return f; }
    }
    static class Job { int op; double at, run, start = -1; int state; Job(int o, double a, double r) { op=o; at=a; run=r; } }
    interface Late { boolean late(Hist h, double waited, double T); }
    record Rule(String name, double margin, double quantile, String others, boolean none, boolean always, double hold) {
        Rule(String name, double margin, double quantile, String others, boolean none, boolean always) { this(name, margin, quantile, others, none, always, 0); } }
    // others: "any" (0.10.1), "viable" (a waiting candidate that can still finish), "loses" (a viable one that would miss if this one runs)
    static class World {
        Rule rule; int W; double T; double lastLoss = -1e18;
        /** Waiting took away a chance this candidate had. */
        void missed(Job j, double waited, double now) { Hist x = h[j.op]; if (x.count == 0 ? waited > 0.5 : x.fit(waited, T, 0) < x.fit(0, T, 0)) lastLoss = now; } Hist[] h; ArrayDeque<Job> q = new ArrayDeque<>(); List<Job> running = new ArrayList<>();
        boolean fits(Hist x, double waited) { // may this candidate still finish?
            if (x.count == 0) return true;
            int fresh = x.fit(0, T, 0); if (fresh == 0) return false;
            return !lateBy(x, waited, 0, .5); }
        boolean lateBy(Hist x, double waited, double margin, double quantile) {
            int fresh = x.fit(0, T, margin), left = x.fit(waited, T, margin);
            return fresh == 0 || (quantile == 0 ? left == 0 : left < quantile * fresh); }
        boolean skip(Job c, double now) {
            if (rule.none) return false;
            Hist x = h[c.op]; double waited = now - c.at; boolean late = false;
            if (x.count > 0) {
                if (rule.always) late = x.median * 1.125 > T - waited;
                else late = lateBy(x, waited, rule.name.startsWith("V") ? 0 : rule.margin, rule.quantile);
                boolean hopeless = rule.always || x.fit(0, T, rule.name.startsWith("V") ? 0 : rule.margin) > 0 && x.fastest > T - waited;
                if (hopeless && x.fit(waited, T, 0) == 0) lastLoss = now;
                boolean pressed = rule.hold == 0 || now - lastLoss < rule.hold * T;
                if (rule.name.startsWith("V")) {
                    if (now - x.lastStart < T) { if (hopeless) return true;
                        if (pressed && lateBy(x, waited, 0, rule.quantile)) { int free = W - running.size(), v = 0; for (Job j : q) if (v < free && fits(h[j.op], now - j.at)) v++; if (v >= free) return true; }
                        if (rule.margin > 0 && lateBy(x, waited, 0, rule.margin) && loses(c, now)) return true; } }
                else if (late && now - x.lastStart < T && (hopeless || pressed && need(c, now))) return true;
            }
            x.probing = late && now - x.lastStart >= T; x.lastStart = now; return false;
        }
        boolean need(Job c, double now) {
            int free = W - running.size(); int waiting = 0;
            if (rule.others.equals("loses")) return loses(c, now);
            if (rule.others.equals("gain")) { Hist x = h[c.op]; double p = x.size() == 0 ? 1 : (double) x.fit(now - c.at, T, 0) / x.size(); return finished(null, now) > finished(c, now) + p; }
            for (Job j : q) if (rule.others.equals("any") || fits(h[j.op], now - j.at)) waiting++;
            return waiting >= free;
        }
        /** Would a waiting candidate miss its deadline because this one runs? Greedy schedule with usual run times. */
        boolean loses(Job c, double now) {
            return finished(null, now) > finished(c, now); }
        int finished(Job c, double now) {
            PriorityQueue<Double> free = new PriorityQueue<>();
            for (Job r : running) free.add(Math.max(now, Math.min(r.start + (h[r.op].count == 0 ? 0 : h[r.op].median), r.at + T)));
            while (free.size() < W) free.add(now);
            int done = 0;
            if (c != null) { free.poll(); free.add(Math.min(now + h[c.op].median, c.at + T)); }
            for (Job j : q) { double t = Math.max(free.peek(), j.at); double m = h[j.op].count == 0 ? 0 : h[j.op].median;
                if (t + m <= j.at + T) { free.poll(); free.add(t + m); done++; } }
            return done;
        }
    }
    /** valid per op and calls per op; jobs sorted by time. */
    static double[][] run(Rule rule, int W, double T, int ops, List<Job> jobs, long seed, double noise) {
        World w = new World(); w.rule = rule; w.W = W; w.T = T; w.h = new Hist[ops]; for (int i=0;i<ops;i++) w.h[i]=new Hist();
        Random r = new Random(seed); double[] valid = new double[ops], calls = new double[ops];
        // events: arrivals in order; worker completions
        PriorityQueue<double[]> done = new PriorityQueue<>(Comparator.comparingDouble(a -> a[0])); Map<Integer, Job> byId = new HashMap<>(); int id = 0, next = 0;
        double now = 0;
        while (next < jobs.size() || !done.isEmpty()) {
            double ta = next < jobs.size() ? jobs.get(next).at : 1e18, td = done.isEmpty() ? 1e18 : done.peek()[0];
            if (ta <= td) { now = Math.max(now, ta); Job j = jobs.get(next++); calls[j.op]++; if (w.q.size() < 32) w.q.add(j); }
            else { double[] e = done.poll(); now = Math.max(now, e[0]); Job j = byId.remove((int) e[1]); w.running.remove(j);
                boolean ok = e[2] == 1; if (ok) valid[j.op]++; else w.missed(j, j.start - j.at, now);
                double nanos = now - j.start; Hist x = w.h[j.op];
                if (ok || nanos > x.median) { if (ok && x.probing) { x.count = 0; x.probing = false; } x.add(nanos); } }
            // simultaneous arrivals are microseconds apart, so dispatch after each event
            double t = now;
            for (Iterator<Job> it = w.q.iterator(); it.hasNext(); ) { Job j = it.next(); if (t - j.at >= T) { it.remove(); w.missed(j, T, t); } } // expired while waiting
            while (w.running.size() < W && !w.q.isEmpty()) {
                Job j = w.q.poll();
                if (t - j.at >= T || w.skip(j, t)) continue;
                j.start = t; w.running.add(j);
                double over = noise * (0.06 + 0.04 * -Math.log(1 - r.nextDouble()) + (r.nextInt(200) == 0 ? 2 * r.nextDouble() : 0));
                double end = t + j.run + over; boolean ok = end < j.at + T;
                byId.put(id, j); done.add(new double[] { ok ? end : j.at + T + 0.08 * noise, id++, ok ? 1 : 0 });
            }
        }
        return new double[][] { valid, calls };
    }
    record Stream(double[] times, double[] share, double lo, double hi, double period, int burst, double offset) {
        double draw(Random r) { if (times == null) return lo + (hi-lo)*r.nextDouble(); double x = r.nextDouble(); for (int i=0;i<times.length;i++) if ((x -= share[i]) < 0) return times[i]; return times[times.length-1]; }
        double worst() { if (times == null) return hi; double m=0; for (double t: times) m=Math.max(m,t); return m; }
        public String toString() { StringBuilder b = new StringBuilder(); if (times == null) b.append(String.format("%.0f~%.0f", lo, hi)); else for (int i=0;i<times.length;i++) b.append(i>0?",":"").append(String.format("%.0f", times[i])).append(times.length>1?String.format("*%.0f",share[i]*100):""); return b + String.format("@%.0fx%d", period, burst) + (offset>0?String.format("+%.0f",offset):""); }
    }
    static List<Job> jobs(List<Stream> ss, double length, long seed) { Random r = new Random(seed); List<Job> l = new ArrayList<>(); for (int o=0;o<ss.size();o++) { Stream s = ss.get(o); for (double t=s.offset;t<length;t+=s.period) for (int b=0;b<s.burst;b++) l.add(new Job(o,t,s.draw(r))); } l.sort(Comparator.comparingDouble(j -> j.at)); return l; }
    static List<Job> copy(List<Job> l) { List<Job> c = new ArrayList<>(); for (Job j : l) c.add(new Job(j.op,j.at,j.run)); return c; }
    static final List<Rule> RULES = List.of(
        new Rule("0.9.1",0,0,"",true,false),
        new Rule("0.10.0",.125,.5,"",false,true),
        new Rule("0.10.1",.125,.5,"any",false,false),
        new Rule("q100+loses",0,1,"loses",false,false),
        new Rule("V-halfpress4+l50",0.5,.5,"viable",false,false,4),
        new Rule("V-halfpress4+l75",0.75,.5,"viable",false,false,4),
        new Rule("V-halfpress4+l90",0.9,.5,"viable",false,false,4),
        new Rule("V-halfpress4+l100",1,.5,"viable",false,false,4),
        new Rule("V-q25+l50",0.5,.25,"viable",false,false,0),
        new Rule("V-q25+l75",0.75,.25,"viable",false,false,0),
        new Rule("V-q25+l90",0.9,.25,"viable",false,false,0),
        new Rule("V-q25+l100",1,.25,"viable",false,false,0),
        new Rule("V-half+l75",.75,.5,"viable",false,false,0),
        new Rule("V-half+l100",1,.5,"viable",false,false,0));
    static Stream parse(String t) { String[] p = t.split("[@x+]"); double off = p.length>3?Double.parseDouble(p[3]):0; double per=Double.parseDouble(p[1]); int b=Integer.parseInt(p[2]);
        if (p[0].contains("~")) { String[] q=p[0].split("~"); return new Stream(null,null,Double.parseDouble(q[0]),Double.parseDouble(q[1]),per,b,off); }
        String[] c=p[0].split(","); double[] a=new double[c.length], s=new double[c.length]; for (int i=0;i<c.length;i++){String[] q=c[i].split("\\*"); a[i]=Double.parseDouble(q[0]); s[i]=q.length>1?Double.parseDouble(q[1])/100:1;} return new Stream(a,s,0,0,per,b,off); }
    public static void main(String[] a) {
        String[] fixed = { "250/2/115@500x4","250/2/115@1000x4","250/4/115@500x8","250/2/116@700x3","250/2/116@700x3/400@700x1","250/2/116@700x3/10@700x1",
            "250/2/225@200x1","250/2/230@1000x2","250/2/300*60,10*40@200x1","250/2/230@100x1","250/2/100@45x1","100/2/25@8.333x1","100/2/40@8.333x1","100/2/10@100x12","100/2/20@100x12","100/2/20@200x24","100/2/30@100x12","100/2/40@100x12","100/2/34*20,4*80@8.333x1","100/2/34*20,4*80@200x24","100/2/68*20,8*80@8.333x1","100/2/68*20,8*80@200x24","250/2/85*20,10*80@8.333x1","250/2/50~150@40x1","100/2/20~40@10x1","250/2/120@500x4","250/2/120@700x3/400@700x1","250/2/120@700x3/10@700x1","250/4/120@500x8","100/4/47@139x9","250/4/120@309x10","100/8/70*56,45*44@24x4" };
        System.out.printf("%-34s", "condition (total % valid)"); for (Rule r : RULES) System.out.printf("%14s", r.name.length()>13?r.name.substring(0,13):r.name); System.out.println();
        for (String f : fixed) { String[] p=f.split("/"); List<Stream> ss=new ArrayList<>(); for (int i=2;i<p.length;i++) ss.add(parse(p[i])); System.out.printf("%-34s", f);
            for (Rule r : RULES) { double v=0,c=0; for (int k=0;k<3;k++) { double[][] o=run(r,Integer.parseInt(p[1]),Double.parseDouble(p[0]),ss.size(),jobs(ss,60000,k),k,1); for (int i=0;i<ss.size();i++){v+=o[0][i];c+=o[1][i];} } System.out.printf("%14.1f",100*v/c);} System.out.println(); }
        int n = Integer.parseInt(a[0]), first = a.length > 1 ? Integer.parseInt(a[1]) : 0; int R = RULES.size();
        record Out(boolean feasible, String name, double[] loss, double[] tot) {}
        var outs = java.util.stream.IntStream.range(first, first + n).parallel().mapToObj(k -> { Random rnd = new Random(k * 7919L + 1);
            double T = new double[]{50,100,250,500,1000}[rnd.nextInt(5)]; int W = new int[]{1,2,3,4,8}[rnd.nextInt(5)]; int ops = 1+rnd.nextInt(3); List<Stream> ss=new ArrayList<>();
            for (int o=0;o<ops;o++) { int kind=rnd.nextInt(5); double base=T*(kind==4?1+rnd.nextDouble():0.04+0.96*rnd.nextDouble()); int burst=1+rnd.nextInt(kind==4?2:rnd.nextBoolean()?12:4); double per=Math.max(1,Math.round(T*(0.1+4*rnd.nextDouble()*rnd.nextDouble()*1.5))); double off=rnd.nextBoolean()?0:Math.round(per*rnd.nextDouble());
                if (kind==1) { double f=0.05+0.9*rnd.nextDouble(); ss.add(new Stream(new double[]{base,base*rnd.nextDouble()},new double[]{f,1-f},0,0,per,burst,off)); }
                else if (kind==2) ss.add(new Stream(null,null,base*(0.3+0.7*rnd.nextDouble()),base,per,burst,off)); else ss.add(new Stream(new double[]{base},new double[]{1},0,0,per,burst,off)); }
            double[][][] all=new double[R][][]; double len=T*250; double noise = k%4==3 ? 40*T/250 : 1; // every fourth run has macOS-like wake-ups
            for (int i=0;i<R;i++) all[i]=run(RULES.get(i),W,T,ops,jobs(ss,len,k),k,noise);
            boolean feasible=true; int cap=0; for (int o=0;o<ops;o++) if (ss.get(o).worst()<T*0.99) feasible &= all[0][0][o]>=.995*all[0][1][o]; else cap++;
            if (cap==ops) return null;
            double c=0; for (int o=0;o<ops;o++) c+=all[0][1][o]; double[] tot=new double[R], loss=new double[R];
            for (int i=0;i<R;i++) { for (int o=0;o<ops;o++) { tot[i]+=100*all[i][0][o]/c; if (ss.get(o).worst()<T*0.99) loss[i]=Math.max(loss[i],100*(all[0][0][o]-all[i][0][o])/all[0][1][o]); } }
            return new Out(feasible,(int)T+"/"+W+"/"+ss+(noise>1?" noisy":""),loss,tot); }).filter(Objects::nonNull).toList();
        for (var o : outs) { var b = new StringBuilder("ROW\t" + o.feasible + "\t" + o.name); for (double d : o.loss) b.append(String.format("\t%.2f", d)); for (double d : o.tot) b.append(String.format("\t%.2f", d)); System.out.println(b); }
        long nf=outs.stream().filter(o->o.feasible).count(), no=outs.size()-nf;
        System.out.printf("%nrandom: feasible %d, not feasible %d%nfeasible: loss of the worst operation against 0.9.1. overload: share of all calls valid%n%-22s %8s %8s %6s | %8s %8s %8s %8s %8s%n",nf,no,"rule","meanLoss","worst",">1pp","mean","<091-1","worst","<101-3","worst");
        for (int i=0;i<R;i++) { final int x=i; var f=outs.stream().filter(o->o.feasible).toList(); var v=outs.stream().filter(o->!o.feasible).toList();
            var wf=f.stream().max(Comparator.comparingDouble(o->o.loss[x])).get(); var w9=v.stream().max(Comparator.comparingDouble(o->o.tot[0]-o.tot[x])).get(); var w1=v.stream().max(Comparator.comparingDouble(o->o.tot[2]-o.tot[x])).get();
            System.out.printf("%-22s %8.3f %8.2f %6d | %8.2f %8d %8.2f %8d %8.2f%n",RULES.get(i).name,f.stream().mapToDouble(o->o.loss[x]).average().getAsDouble(),wf.loss[x],f.stream().filter(o->o.loss[x]>1).count(),v.stream().mapToDouble(o->o.tot[x]).average().getAsDouble(),v.stream().filter(o->o.tot[0]-o.tot[x]>1).count(),w9.tot[0]-w9.tot[x],v.stream().filter(o->o.tot[2]-o.tot[x]>3).count(),w1.tot[2]-w1.tot[x]); }
        for (int i=2;i<R;i++) { final int x=i; System.out.println("\n"+RULES.get(i).name); 
            outs.stream().filter(o->o.feasible).sorted(Comparator.comparingDouble(o->-o.loss[x])).limit(4).forEach(o->System.out.printf("  feasible loss %.1f  %s%n",o.loss[x],o.name));
            outs.stream().filter(o->!o.feasible).sorted(Comparator.comparingDouble(o->o.tot[x]-o.tot[0])).limit(3).forEach(o->System.out.printf("  below 0.9.1 %.1f -> %.1f  %s%n",o.tot[0],o.tot[x],o.name));
            outs.stream().filter(o->!o.feasible).sorted(Comparator.comparingDouble(o->o.tot[x]-o.tot[2])).limit(3).forEach(o->System.out.printf("  below 0.10.1 %.1f -> %.1f  %s%n",o.tot[2],o.tot[x],o.name)); }
    }
}
