package cz.marek.casovaosa;

import java.io.IOException;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;

/**
 * Sledování polohy bez jediného volání Androidu, takže jde celé zkoušet na počítači.
 * První část rozhoduje, kdy smí běžet GPS: na místě je vypnutá a probudí ji až pohyb. Druhá část skládá z bodů pobyty a cesty.
 */
final class Track {
    /** Jeden zapsaný bod; t = UTC v sekundách, st = kroky od startu telefonu (-1 = neznámé), still = telefon ležel na místě. */
    static final class P {
        final long t, st;
        final double la, lo, acc, sp;
        final int off;
        final boolean still;
        P(long t, double la, double lo, double acc, double sp, long st, int off, boolean still) { this.t = t; this.la = la; this.lo = lo; this.acc = acc; this.sp = sp; this.st = st; this.off = off; this.still = still; }
        long w() { return t + off; }
    }

    static final int STILL = 0, GPS = 1, NET = 2;
    static final int GPS_EVERY = 15, NET_EVERY = 60, STILL_EVERY = 480;
    private static final int PROBE = 150, STOP = 300, KEEP = 9 * Geo.DAY;

    private final Store db;
    private final List<P> buf = new ArrayList<>(), recent = new ArrayList<>();
    private boolean moving, probe, sure;         // probe = jen se ověřuje, sure = už je důvod zapnout GPS
    private int farNet;
    private long steps0;
    private double ala, alo;                    // kde telefon naposledy ležel
    private boolean anchor;
    private long moveSince, lastSaved, lastAny, lastGps, gpsSince, steps = -1, armAfter, back = 60, builtAt;
    private List<Trip> trips;
    private List<Spot> spots;
    private long learned;

    Track(Store db) {
        this.db = db;
        List<P> l = db.raw(0);
        if (!l.isEmpty()) { P p = l.get(l.size() - 1); ala = p.la; alo = p.lo; anchor = true; lastSaved = p.t; }
    }

    // ---------------------------------------------------------------- kdy měřit
    private static double m(double a, double b, double c, double d) { return Geo.dist(a, b, c, d) * 1000; }

    private void start(long t, boolean sure) { moving = probe = true; this.sure = sure; farNet = sure ? 1 : 0; steps0 = steps; moveSince = gpsSince = lastGps = t; recent.clear(); }

    private void stop(long t, double la, double lo, boolean same) {
        moving = false; probe = false;
        if (!same) { ala = la; alo = lo; anchor = true; back = 60; }
        recent.clear();
        armAfter = t + (same ? back : 0);
        if (same) back = Math.min(600, back * 2);           // telefon se jen hýbe na stole nebo po bytě: ptát se míň často
        save(new P(Math.max(t, lastSaved + 1), ala, alo, 30, 0, steps, Geo.localOff(t), true));
        flush();
        build(t);
    }

    private void save(P p) { if (p.t <= lastSaved) return; buf.add(p); lastSaved = p.t; if (buf.size() >= 8) flush(); }

    synchronized void flush() { if (buf.isEmpty()) return; db.rawAdd(buf); buf.clear(); }

    /** Nová poloha z kteréhokoli zdroje. */
    synchronized void fix(long t, double la, double lo, double acc, double sp, boolean gps) {
        if (acc <= 0) acc = 50;
        if (acc > 1000 || Math.abs(la) > 90 || Math.abs(lo) > 180) return;
        lastAny = Math.max(lastAny, t);
        if (gps && acc <= 100) lastGps = t;
        if (!anchor) { if (acc > 200) return; ala = la; alo = lo; anchor = true; save(new P(t, la, lo, acc, 0, steps, Geo.localOff(t), true)); flush(); return; }
        double far = m(ala, alo, la, lo);
        if (!moving) {
            if (far <= Math.max(150, acc * 1.5)) { if (t - lastSaved >= 600) { save(new P(t, ala, alo, 30, 0, steps, Geo.localOff(t), true)); flush(); if (t - builtAt > 1800) build(t); } return; }
            if (acc > 300) return;
            start(t, true);
        }
        if (probe) {
            // z GPS stačí jedna poloha jinde, síť se plete, tak musí být dvě
            if (gps ? far > Math.max(80, acc * 1.5) : far > Math.max(150, acc * 2) && ++farNet > 1) { probe = false; back = 60; if (!gps) gpsSince = t; }
            else { if (!gps && far > Math.max(150, acc * 2)) sure(t); if (t - moveSince >= PROBE) stop(t, 0, 0, true); return; }
        }
        P p = new P(t, la, lo, acc, gps ? Math.max(0, sp) : -1, steps, Geo.localOff(t), false);
        if (acc <= 100 && t - lastSaved >= 8 && (gps || t - lastGps > 100)) save(p);
        recent.add(p);
        while (recent.size() > 2 && recent.get(1).t < t - STOP) recent.remove(0);
        if (t - moveSince < STOP || recent.get(0).t > t - STOP + 60) return;
        // stojí: posledních pět minut do 80 m; bez GPS (uvnitř budovy) stačí shoda podle sítě
        boolean inside = t - lastGps > STOP;
        double sa = 0, so = 0, sw = 0;
        for (P q : recent) if (inside || q.acc <= 100) { double w = 1 / Math.max(5, q.acc); sa += q.la * w; so += q.lo * w; sw += w; }
        if (sw == 0) return;
        sa /= sw; so /= sw;
        for (P q : recent) if ((inside || q.acc <= 100) && m(sa, so, q.la, q.lo) > (inside ? Math.max(150, q.acc) : 80)) return;
        stop(t, sa, so, false);
    }

    /** Čidlo pohybu: chvíli měřit a zjistit, jestli telefon opravdu někam jede. */
    synchronized void motion(long t) { if (!moving) start(t, false); }

    private void sure(long t) { if (!sure) { sure = true; gpsSince = t; } }

    synchronized void steps(long t, long total) { steps = total; if (steps0 < 0) steps0 = total; if (moving && probe && steps - steps0 > 60) sure(t); }

    /** Občasná kontrola, i když žádná poloha nepřichází. */
    synchronized void pulse(long t) {
        if (moving && probe && t - moveSince >= PROBE) stop(t, 0, 0, true);
        else if (moving && t - Math.max(lastAny, moveSince) > 900) { P p = buf.isEmpty() ? null : buf.get(buf.size() - 1); if (p == null) { List<P> l = db.raw(lastSaved); p = l.isEmpty() ? null : l.get(l.size() - 1); } moving = false; probe = false; if (p != null) { ala = p.la; alo = p.lo; } recent.clear(); flush(); build(t); }
        if (moving && t - builtAt > 900) { flush(); build(t); }
    }

    /** Co má teď běžet: STILL nic kromě sítě jednou za pár minut, GPS, nebo NET, když GPS uvnitř budovy nechytá. */
    synchronized int want(long t) {
        if (!moving) return STILL;
        if (probe && !sure) return NET;
        if (t - Math.max(lastGps, gpsSince) <= 90) return GPS;
        if (t - Math.max(lastGps, gpsSince) <= 270) return NET;
        gpsSince = t;                           // po třech minutách zase zkusit GPS
        return GPS;
    }

    /** Kdy nejdřív znovu zapnout čidlo pohybu. */
    synchronized long armAfter() { return armAfter; }

    synchronized boolean moving() { return moving; }

    /** Kde je telefon teď; null = ještě žádná poloha. Čas je místní, stejně jako v historii. */
    synchronized Map<String, Object> here() {
        if (!anchor) return null;
        boolean go = moving && !probe;
        P p = go && !recent.isEmpty() ? recent.get(recent.size() - 1) : null;
        long t = p != null ? p.t : Math.max(lastAny, lastSaved);
        return Json.obj("go", go, "la", p != null ? p.la : ala, "lo", p != null ? p.lo : alo, "w", t + Geo.localOff(t));
    }

    // ---------------------------------------------------------------- skládání dne
    /** Přepíše poslední dva dny podle nasbíraných bodů. Vrací true, když se něco změnilo. */
    synchronized boolean build(long t) {
        builtAt = t;
        try {
            if (Json.yes(db.get("demo"))) db.wipe();
            db.rawDrop(t - KEEP);
            List<P> raw = db.raw(0);
            if (raw.isEmpty()) return false;
            if (trips == null || t - learned > 12 * 3600) { learn(raw.get(0).w()); learned = t; }
            int today = (int) Math.floorDiv(raw.get(raw.size() - 1).w(), (long) Geo.DAY);
            TreeMap<Integer, Geo.Day> all = days(raw), out = new TreeMap<>();
            for (int d = today - 1; d <= today; d++) if (all.containsKey(d)) out.put(d, all.get(d));
            return !out.isEmpty() && db.addDays(out, new Geo.Progress() { public void at(double x) { } }) > 0;
        } catch (IOException e) { return false; }
    }

    synchronized void forget() { trips = null; }

    /** Po smazání všech dat začít znovu. */
    synchronized void reset() { buf.clear(); recent.clear(); anchor = moving = probe = false; lastSaved = 0; trips = null; }

    private TreeMap<Integer, Geo.Day> days(List<P> raw) {
        TreeMap<Integer, Geo.Day> out = new TreeMap<>();
        List<P> pts = filter(raw);
        List<Map<String, Object>> segs = segments(pts);
        List<Map<String, Object>> nights = new ArrayList<>();        // kde se spí, tam se neptat
        for (Map<String, Object> g : segs) { long n = Math.floorDiv(Geo.l(g, "s") - 3 * 3600 + Geo.DAY - 1, (long) Geo.DAY) * Geo.DAY + 3 * 3600; if (g.get("k").equals("v") && n < Geo.l(g, "e") && Geo.l(g, "e") - Geo.l(g, "s") > 4 * 3600) nights.add(g); }
        for (Map<String, Object> g : segs) {
            guess(g, pts.get(pts.size() - 1).w());
            if (g.get("k").equals("v")) for (Map<String, Object> x : nights) if (m(Geo.d(g, "la"), Geo.d(g, "lo"), Geo.d(x, "la"), Geo.d(x, "lo")) < 150) g.remove("q");
            for (int d = (int) Math.floorDiv(Geo.l(g, "s"), (long) Geo.DAY); d <= Math.floorDiv(Geo.l(g, "e") - 1, (long) Geo.DAY); d++) {
                Geo.Day x = out.get(d);
                if (x == null) out.put(d, x = new Geo.Day());
                x.segs.add(g);
                if (g.get("k").equals("a")) for (P p : pts) if (!p.still && p.w() >= Geo.l(g, "s") && p.w() <= Geo.l(g, "e") && Math.floorDiv(p.w(), (long) Geo.DAY) == d) x.pts.add(Json.arr(p.w(), Geo.round(p.la, 6), Geo.round(p.lo, 6)));
            }
        }
        return out;
    }

    /** Vyhodí nepřesné body a osamělé skoky tam a zpátky. */
    static List<P> filter(List<P> raw) {
        List<P> l = new ArrayList<>(), out = new ArrayList<>();
        for (P p : raw) if ((p.acc <= 100 || p.still) && (l.isEmpty() || p.w() > l.get(l.size() - 1).w())) l.add(p);
        for (int i = 0; i < l.size(); i++) {
            P p = l.get(i);
            if (i > 0 && i < l.size() - 1 && !p.still) {
                P a = out.get(out.size() - 1), b = l.get(i + 1);
                double x = m(a.la, a.lo, p.la, p.lo), y = m(p.la, p.lo, b.la, b.lo), z = m(a.la, a.lo, b.la, b.lo);
                if (x > 200 && y > 200 && x + y > 4 * Math.max(z, 60)) continue;
            }
            out.add(p);
        }
        return out;
    }

    private static final class Stay { int a, z; double la, lo; Stay(int a, int z, double la, double lo) { this.a = a; this.z = z; this.la = la; this.lo = lo; } }

    /** Pobyty: aspoň 5 minut do 100 m, krátké odskočení polohy nevadí. Mezi nimi cesty rozdělené podle rychlosti a kroků. */
    static List<Map<String, Object>> segments(List<P> p) {
        List<Stay> st = new ArrayList<>();
        int n = p.size(), i = 0;
        while (i < n) {
            double la = p.get(i).la, lo = p.get(i).lo, w = p.get(i).still ? 20 : 1;
            int j = i;
            for (int k = i + 1; k < n; ) {
                P q = p.get(k);
                if (m(la, lo, q.la, q.lo) < 100) { double qw = q.still ? 20 : 1; la += (q.la - la) * qw / (w + qw); lo += (q.lo - lo) * qw / (w + qw); w += qw; j = k++; continue; }
                int r = k;                       // vrátí se do tří minut?
                while (r < n && r < k + 8 && p.get(r).t - p.get(j).t <= 180 && m(la, lo, p.get(r).la, p.get(r).lo) >= 100) r++;
                if (r < n && r < k + 8 && p.get(r).t - p.get(j).t <= 180) k = r; else break;
            }
            long stay = p.get(j).t - p.get(i).t;
            boolean solid = false;
            for (int k = i; k <= j && !solid; k++) solid = p.get(k).still;
            if (stay >= (solid ? 240 : 300) || solid && i == j && (i == 0 || j == n - 1)) {
                Stay s = new Stay(i, j, la, lo), q = st.isEmpty() ? null : st.get(st.size() - 1);
                if (q != null && m(q.la, q.lo, la, lo) < 120 && p.get(i).t - p.get(q.z).t < 420) { q.z = j; q.la = (q.la + la) / 2; q.lo = (q.lo + lo) / 2; } else st.add(s);
                i = j + 1;
            } else i++;
        }
        List<Map<String, Object>> out = new ArrayList<>();
        for (int k = 0; k <= st.size(); k++) {
            Stay a = k > 0 ? st.get(k - 1) : null, b = k < st.size() ? st.get(k) : null;
            int from = a == null ? 0 : a.z, to = b == null ? n - 1 : b.a;
            if (to > from) moves(p, from, to, a, b, out);
            if (b != null) {
                long s = p.get(b.a).w(), e = Math.max(p.get(b.z).w(), s + 60);
                out.add(Json.obj("k", "v", "s", s, "e", e, "la", Geo.round(b.la, 6), "lo", Geo.round(b.lo, 6), "t", 1L));
            }
        }
        // mezi dvěma pobyty na stejném místě se nic nestalo: spojit
        for (int k = 0; k + 1 < out.size(); ) {
            Map<String, Object> a = out.get(k), b = out.get(k + 1);
            if (a.get("k").equals("v") && b.get("k").equals("v") && m(Geo.d(a, "la"), Geo.d(a, "lo"), Geo.d(b, "la"), Geo.d(b, "lo")) < 150) { a.put("e", b.get("e")); out.remove(k + 1); } else k++;
        }
        return out;
    }

    private static final class Run { boolean car; int a, z; Run(boolean car, int a, int z) { this.car = car; this.a = a; this.z = z; } }

    private static double path(List<P> p, int a, int z) { double k = 0; for (int i = a; i < z; i++) k += m(p.get(i).la, p.get(i).lo, p.get(i + 1).la, p.get(i + 1).lo); return k; }

    private static void moves(List<P> p, int from, int to, Stay a, Stay b, List<Map<String, Object>> out) {
        double all = path(p, from, to);
        if (all < 150 || p.get(to).t - p.get(from).t < 60) return;
        if (a != null && b != null && m(a.la, a.lo, b.la, b.lo) < 150) {         // jen poskakovala poloha kolem jednoho místa
            double far = 0;
            for (int i = from; i <= to; i++) far = Math.max(far, m(a.la, a.lo, p.get(i).la, p.get(i).lo) - (p.get(i).sp < 0 ? p.get(i).acc : 0));
            if (far < 180) return;
        }
        List<Run> runs = new ArrayList<>();
        for (int i = from; i < to; i++) {
            int x = i, y = i + 1;                // rychlost za okolní minutu a půl, ať ji nerozhodí jeden bod
            while (x > from && p.get(i).t - p.get(x - 1).t <= 45) x--;
            while (y < to && p.get(y + 1).t - p.get(i + 1).t <= 45) y++;
            double dt = Math.max(1, p.get(y).t - p.get(x).t), v = path(p, x, y) / dt * 3.6;
            long s0 = p.get(x).st, s1 = p.get(y).st;
            boolean foot = s0 >= 0 && s1 > s0 && (s1 - s0) / dt > 1.1 && v < 17, car = !foot && v > 9.5;
            if (!runs.isEmpty() && runs.get(runs.size() - 1).car == car) runs.get(runs.size() - 1).z = y > i ? i + 1 : i; else runs.add(new Run(car, i, i + 1));
        }
        for (boolean again = true; again; ) {    // semafor, zastávka nebo přecházení silnice není samostatná cesta
            again = false;
            for (int i = 0; i < runs.size() && runs.size() > 1; i++) {
                Run r = runs.get(i);
                double k = path(p, r.a, r.z);
                long t = p.get(r.z).t - p.get(r.a).t;
                boolean edge = i == 0 || i == runs.size() - 1;
                if (!(r.car ? k < 350 : edge ? k < 120 && t < 240 : t < 200 || k < 80)) continue;
                r.car = !r.car;
                for (int q = 0; q + 1 < runs.size(); ) if (runs.get(q).car == runs.get(q + 1).car) { runs.get(q).z = runs.get(q + 1).z; runs.remove(q + 1); } else q++;
                again = true;
                break;
            }
        }
        for (Run r : runs) {
            P x = p.get(r.a), y = p.get(r.z);
            double k = path(p, r.a, r.z) / 1000, h = Math.max(1, y.t - x.t) / 3600.0, v = k / h, top = 0;
            for (int i = r.a; i + 2 <= r.z; i += 2) top = Math.max(top, path(p, i, i + 2) / Math.max(1, p.get(i + 2).t - p.get(i).t) * 3.6);
            String mode = !r.car ? v > 8.5 && k > 1 ? "run" : "walk" : v > 250 && k > 150 ? "plane" : v < 24 && top < 38 && k < 60 ? "bike" : "car";
            boolean first = r.a == from && a != null, end = r.z == to && b != null;
            Map<String, Object> g = Json.obj("k", "a", "s", x.w(), "e", y.w(), "la", Geo.round(first ? a.la : x.la, 6), "lo", Geo.round(first ? a.lo : x.lo, 6),
                "la2", Geo.round(end ? b.la : y.la, 6), "lo2", Geo.round(end ? b.lo : y.lo, 6), "m", mode, "km", Geo.round(k, 3), "t", 1L);
            if (Geo.l(g, "e") > Geo.l(g, "s")) out.add(g);
        }
    }

    // ---------------------------------------------------------------- co už aplikace zná
    private static final class Trip { double la, lo, la2, lo2; String m; int w; }
    private static final class Spot { double la, lo; String pid, nm, ty; }

    /** Jak se kudy jezdívá a která místa jsou známá. Vlastní neověřené odhady se nepočítají. */
    private void learn(long fresh) throws IOException {
        trips = new ArrayList<>();
        spots = new ArrayList<>();
        Map<String, String> names = new java.util.HashMap<>();
        for (Object o : db.names()) names.put(Json.str(Json.map(o).get("key")), Json.str(Json.map(o).get("name")));
        Set<String> seen = new HashSet<>();
        List<Object[]> sums = db.sums();
        for (int i = sums.size() - 1; i >= 0; i--) for (Object o : Json.list(Json.map(Json.parse((String) sums.get(i)[1])).get("v"))) {
            Map<String, Object> v = Json.map(o);
            boolean own = Json.num(v.get("t")) != 0, sure = Json.num(v.get("u")) != 0;
            if (own && !sure && (Json.num(v.get("q")) != 0 || Geo.l(v, "s") >= fresh) || Geo.g(v) != 0) continue;
            String pid = Json.str(v.get("pid")), key = pid.isEmpty() ? String.format(java.util.Locale.ROOT, "%.3f,%.3f", Geo.d(v, "la"), Geo.d(v, "lo")) : pid;
            if (!seen.add(key)) continue;
            Spot s = new Spot();
            s.la = Geo.d(v, "la"); s.lo = Geo.d(v, "lo"); s.pid = pid; s.ty = Json.str(v.get("ty"));
            s.nm = names.get(key) != null && !names.get(key).isEmpty() ? names.get(key) : Json.str(v.get("nm"));
            spots.add(s);
        }
        long last = sums.isEmpty() ? 0 : Json.lng(sums.get(sums.size() - 1)[0]);
        for (long d = Math.max(last - 400, 0); d <= last; d += 20) for (Object[] r : db.between(d, Math.min(last, d + 19)))
            for (Map<String, Object> g : Geo.Day.of(Json.parse((String) r[1])).segs) {
                if (!"a".equals(g.get("k")) || Geo.g(g) != 0 || "other".equals(g.get("m")) || Json.num(g.get("t")) != 0 && Json.num(g.get("u")) == 0) continue;
                Trip t = new Trip();
                t.la = Geo.d(g, "la"); t.lo = Geo.d(g, "lo"); t.la2 = Geo.d(g, "la2"); t.lo2 = Geo.d(g, "lo2"); t.m = Json.str(g.get("m")); t.w = Json.num(g.get("u")) != 0 ? 4 : 1;
                trips.add(t);
            }
    }

    /** Doplní, co jde poznat z minulosti; u zbytku nastaví q=1 a aplikace se zeptá. */
    private void guess(Map<String, Object> g, long now) {
        double la = Geo.d(g, "la"), lo = Geo.d(g, "lo");
        if (g.get("k").equals("v")) {
            List<Spot> near = new ArrayList<>();
            Spot best = null;
            double bd = 90;
            for (Spot s : spots) { double x = m(la, lo, s.la, s.lo); if (x < 90) { near.add(s); if (x < bd) { bd = x; best = s; } } }
            Set<String> named = new HashSet<>();
            boolean home = false;
            for (Spot s : near) { if (!s.nm.isEmpty()) named.add(s.nm); if (!s.ty.isEmpty()) { home = true; best = s; } }
            if (best != null && (home || named.size() < 2)) { if (!best.pid.isEmpty()) g.put("pid", best.pid); if (!best.nm.isEmpty()) g.put("nm", best.nm); if (!best.ty.isEmpty()) g.put("ty", best.ty); }
            // ptát se jen na skončené pobyty aspoň 10 minut: na nové místo, nebo když je na jednom místě víc známých podniků
            else if (Geo.l(g, "e") - Geo.l(g, "s") >= 600 && Geo.l(g, "e") < now) g.put("q", 1L);
            return;
        }
        String m = Json.str(g.get("m"));
        if (m.equals("walk") || m.equals("run") || m.equals("plane")) return;
        double la2 = Geo.d(g, "la2"), lo2 = Geo.d(g, "lo2");
        TreeMap<String, Integer> votes = new TreeMap<>();
        int sum = 0, top = 0;
        String win = m;
        for (Trip t : trips) {
            if (t.m.equals("walk") || t.m.equals("run") || t.m.equals("plane")) continue;
            if (!(m(la, lo, t.la, t.lo) < 350 && m(la2, lo2, t.la2, t.lo2) < 350 || m(la, lo, t.la2, t.lo2) < 350 && m(la2, lo2, t.la, t.lo) < 350)) continue;
            int v = (votes.containsKey(t.m) ? votes.get(t.m) : 0) + t.w;
            votes.put(t.m, v);
            sum += t.w;
            if (v > top) { top = v; win = t.m; }
        }
        if (top >= 2 && top * 10 >= sum * 7) g.put("m", win);
        else if (Geo.d(g, "km") >= 1 && Geo.l(g, "e") < now) { if (top > 0) g.put("m", win); g.put("q", 1L); }
    }
}
