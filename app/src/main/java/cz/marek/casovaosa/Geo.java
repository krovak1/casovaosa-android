package cz.marek.casovaosa;

import java.io.BufferedInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.OffsetDateTime;
import java.time.ZoneId;
import java.time.format.DateTimeParseException;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import javax.xml.parsers.SAXParserFactory;
import org.xml.sax.Attributes;
import org.xml.sax.SAXException;
import org.xml.sax.helpers.DefaultHandler;

/** Exporty polohy a skládání dnů. Stejná pravidla a stejný zápis jako geo.py v programu pro počítač. */
final class Geo {
    static final int DAY = 86400;

    static final class FormatError extends IOException {
        FormatError(String m) { super(m); }
    }

    interface Progress { void at(double f); }

    private static final Map<String, String> MODES = new HashMap<>();
    static {
        String[] m = {"WALKING", "walk", "ON_FOOT", "walk", "HIKING", "walk", "RUNNING", "run", "CYCLING", "bike", "ON_BICYCLE", "bike",
            "IN_PASSENGER_VEHICLE", "car", "IN_VEHICLE", "car", "IN_CAR", "car", "DRIVING", "car", "IN_TAXI", "car", "IN_ROAD_VEHICLE", "car",
            "MOTORCYCLING", "moto", "IN_TWO_WHEELER_VEHICLE", "moto", "IN_BUS", "bus", "IN_TRAM", "tram", "IN_SUBWAY", "metro",
            "IN_TRAIN", "train", "IN_RAIL_VEHICLE", "train", "FLYING", "plane", "IN_FERRY", "boat", "BOATING", "boat", "SAILING", "boat",
            "SKIING", "ski", "SNOWBOARDING", "ski"};
        for (int i = 0; i < m.length; i += 2) MODES.put(m[i], m[i + 1]);
    }

    static double dist(double la1, double lo1, double la2, double lo2) {
        double p1 = Math.toRadians(la1), p2 = Math.toRadians(la2);
        double a = Math.pow(Math.sin((p2 - p1) / 2), 2) + Math.cos(p1) * Math.cos(p2) * Math.pow(Math.sin(Math.toRadians(lo2 - lo1) / 2), 2);
        return 12742 * Math.asin(Math.min(1, Math.sqrt(a)));
    }

    static int localOff(double t) { return ZoneId.systemDefault().getRules().getOffset(Instant.ofEpochSecond((long) t)).getTotalSeconds(); }

    static double round(double v, int k) { double p = Math.pow(10, k); return Math.round(v * p) / p; }

    private static final int NOOFF = Integer.MIN_VALUE;

    /** ISO čas nebo milisekundy -> {UTC sekundy, posun nebo NOOFF}; null když chybí. */
    static double[] time(Object o) {
        if (o == null) return null;
        if (o instanceof Number) return new double[]{((Number) o).doubleValue() / 1000, NOOFF};
        String s = o.toString().trim();
        if (s.isEmpty()) return null;
        if (s.matches("\\d+")) return new double[]{Long.parseLong(s) / 1000.0, NOOFF};
        try {
            OffsetDateTime d = OffsetDateTime.parse(s);
            return new double[]{d.toEpochSecond() + d.getNano() / 1e9, s.endsWith("Z") ? NOOFF : d.getOffset().getTotalSeconds()};
        } catch (DateTimeParseException e) {
            try { return new double[]{LocalDateTime.parse(s).atZone(ZoneId.systemDefault()).toEpochSecond(), NOOFF}; } catch (DateTimeParseException e2) { return null; }
        }
    }

    static double[] ok(double la, double lo) {
        return Math.abs(la) <= 90 && Math.abs(lo) <= 180 && (la != 0 || lo != 0) ? new double[]{round(la, 6), round(lo, 6)} : null;
    }

    private static final Pattern NUM = Pattern.compile("-?\\d+(?:\\.\\d+)?");

    static double[] pll(Object v) {
        if (v instanceof Map) { Object x = Json.map(v).get("latLng"); v = x != null ? x : Json.map(v).get("LatLng"); }
        if (v == null) return null;
        Matcher m = NUM.matcher(v.toString());
        if (!m.find()) return null;
        double a = Double.parseDouble(m.group());
        return m.find() ? ok(a, Double.parseDouble(m.group())) : null;
    }

    private static double[] e7(Object o, String a, String b) {
        Map<String, Object> m = Json.map(o);
        if (m.get(a) == null || m.get(b) == null) return null;
        double la = Json.num(m.get(a)), lo = Json.num(m.get(b));
        if (la > 900000000) la -= 4294967296.0;
        if (lo > 1800000000) lo -= 4294967296.0;
        return ok(la / 1e7, lo / 1e7);
    }

    private static double[] e7(Object o) { return e7(o, "latitudeE7", "longitudeE7"); }

    private static String mode(Object s) {
        String m = MODES.get(Json.str(s).toUpperCase(Locale.ROOT).replaceAll("[^A-Z]+", "_"));
        return m == null ? "other" : m;
    }

    private static String type(Object s) {
        String t = Json.str(s).toUpperCase(Locale.ROOT).replaceAll("[^A-Z]+", "_").replace("TYPE_", "").replace("INFERRED_", "");
        return t.equals("HOME") || t.equals("WORK") ? t : null;
    }

    static final class Day {
        final List<Map<String, Object>> segs = new ArrayList<>();
        final List<Object> pts = new ArrayList<>();

        /** Vrstvy dne; null = není potřeba je držet zvlášť. */
        Day o, i;
        /** Má vrstva vlastní body? Jinak platí body celého dne. */
        boolean has = true;
        final List<Map<String, Object>> fix = new ArrayList<>();

        Map<String, Object> json() {
            Map<String, Object> m = Json.obj("segs", segs);
            if (has) m.put("pts", pts);
            if (o != null) m.put("o", o.json());
            if (i != null) m.put("i", i.json());
            if (!fix.isEmpty()) m.put("fix", fix);
            return m;
        }

        static Day of(Object o) {
            Day d = new Day();
            for (Object g : Json.list(Json.map(o).get("segs"))) d.segs.add(Json.map(g));
            Map<String, Object> m = Json.map(o);
            d.pts.addAll(Json.list(m.get("pts")));
            d.has = m.get("pts") != null;
            if (m.get("o") != null) d.o = of(m.get("o"));
            if (m.get("i") != null) d.i = of(m.get("i"));
            for (Object f : Json.list(m.get("fix"))) d.fix.add(Json.map(f));
            return d;
        }
    }

    static long l(Map<String, Object> g, String k) { return Json.lng(g.get(k)); }
    static double d(Map<String, Object> g, String k) { return Json.num(g.get(k)); }
    static double p(Object pt, int i) { return Json.num(Json.list(pt).get(i)); }
    static int g(Map<String, Object> s) { return (int) Json.num(s.get("g")); }

    /** Úseky a body z jednoho souboru, zatím v UTC. Body jsou v prostých polích, bývají jich miliony. */
    static final class Batch {
        final List<Map<String, Object>> segs = new ArrayList<>();
        private final List<double[]> meta = new ArrayList<>();      // {začátek, konec, posun, je posun přesný}
        private double[] pt = new double[4096], pa = new double[4096], po = new double[4096];
        private int[] pf = new int[4096];
        private int n;

        void seg(double[] s, double[] e, int off, boolean exact, Object... kv) {
            if (s == null || e == null || e[0] <= s[0] || e[0] - s[0] > 60.0 * DAY) return;
            Map<String, Object> g = new LinkedHashMap<>();
            for (int i = 0; i < kv.length; i += 2) if (kv[i + 1] != null && !"".equals(kv[i + 1])) g.put((String) kv[i], kv[i + 1]);
            segs.add(g);
            meta.add(new double[]{s[0], e[0], off, exact ? 1 : 0});
        }

        void point(double t, int off, double[] ll) {
            if (ll == null || t <= 0) return;
            if (n == pt.length) { int c = n * 2; pt = Arrays.copyOf(pt, c); pa = Arrays.copyOf(pa, c); po = Arrays.copyOf(po, c); pf = Arrays.copyOf(pf, c); }
            pt[n] = t; pa[n] = ll[0]; po[n] = ll[1]; pf[n++] = off;
        }

        boolean empty() { return segs.isEmpty() && n == 0; }

        private double[] ks;
        private int[] ko;

        private int off(double t, int o) {
            int i = Arrays.binarySearch(ks, t);
            if (i < 0) i = -i - 2;
            if (i >= 0 && t - ks[i] < 2 * DAY) return ko[i];
            return o == NOOFF ? localOff(t) : o;
        }

        /** Převede na místní čas a rozdělí po dnech. */
        TreeMap<Integer, Day> days() {
            List<double[]> known = new ArrayList<>();
            for (double[] m : meta) if (m[3] == 1) known.add(m);
            Collections.sort(known, new Comparator<double[]>() { public int compare(double[] a, double[] b) { return Double.compare(a[0], b[0]); } });
            ks = new double[known.size()];
            ko = new int[known.size()];
            for (int i = 0; i < ks.length; i++) { ks[i] = known.get(i)[0]; ko[i] = (int) known.get(i)[2]; }
            TreeMap<Integer, Day> out = new TreeMap<>();
            for (int i = 0; i < segs.size(); i++) {
                double[] m = meta.get(i);
                int o = m[3] == 1 ? (int) m[2] : off(m[0], (int) m[2]);
                Map<String, Object> g = new LinkedHashMap<>();
                long s = (long) Math.floor(m[0] + o), e = (long) Math.floor(m[1] + o);
                g.put("s", s);
                g.put("e", e);
                g.putAll(segs.get(i));
                for (long d = Math.floorDiv(s, (long) DAY); d <= Math.floorDiv(e - 1, (long) DAY); d++) day(out, (int) d).segs.add(g);
            }
            Integer[] ix = null;
            boolean sorted = true;
            for (int i = 1; i < n && sorted; i++) sorted = pt[i] >= pt[i - 1];
            if (!sorted) {
                ix = new Integer[n];
                for (int i = 0; i < n; i++) ix[i] = i;
                Arrays.sort(ix, new Comparator<Integer>() { public int compare(Integer a, Integer b) { return Double.compare(pt[a], pt[b]); } });
            }
            for (int k = 0; k < n; k++) {
                int i = ix == null ? k : ix[k];
                long w = (long) Math.floor(pt[i] + off(pt[i], pf[i]));
                List<Object> p = day(out, (int) Math.floorDiv(w, (long) DAY)).pts;
                Object q = p.isEmpty() ? null : p.get(p.size() - 1);
                if (q != null && w - p(q, 0) < 10 && dist(p(q, 1), p(q, 2), pa[i], po[i]) < .008) continue;
                p.add(Json.arr(w, pa[i], po[i]));
            }
            return out;
        }

        private static Day day(TreeMap<Integer, Day> out, int d) {
            Day x = out.get(d);
            if (x == null) out.put(d, x = new Day());
            return x;
        }
    }

    // ---------------------------------------------------------------- formáty
    private static int offOf(double[] t) { return t == null ? NOOFF : (int) t[1]; }

    private static void device(Object item, Batch b) {
        Map<String, Object> x = Json.map(item);
        double[] s = time(x.get("startTime")), e = time(x.get("endTime"));
        if (s == null) return;
        int o = offOf(s);
        boolean ex = x.get("startTimeTimezoneUtcOffsetMinutes") != null;
        if (ex) o = (int) Json.num(x.get("startTimeTimezoneUtcOffsetMinutes")) * 60;
        if (x.get("visit") != null) {
            Map<String, Object> v = Json.map(x.get("visit")), c = Json.map(v.get("topCandidate"));
            if (Json.num(v.get("hierarchyLevel")) > 0) return;
            double[] ll = pll(c.get("placeLocation"));
            Object pid = c.get("placeId") != null ? c.get("placeId") : c.get("placeID");
            if (ll != null) b.seg(s, e, o, ex, "k", "v", "la", ll[0], "lo", ll[1], "pid", pid, "ty", type(c.get("semanticType")));
        } else if (x.get("activity") != null) {
            Map<String, Object> a = Json.map(x.get("activity"));
            double[] p = pll(a.get("start")), q = pll(a.get("end"));
            if (p != null && q != null) b.seg(s, e, o, ex, "k", "a", "la", p[0], "lo", p[1], "la2", q[0], "lo2", q[1],
                "m", mode(Json.map(a.get("topCandidate")).get("type")), "km", km(Json.num(a.get("distanceMeters")), p, q));
        }
        for (Object i : Json.list(x.get("timelinePath"))) {
            Map<String, Object> p = Json.map(i);
            double[] t = p.get("time") != null ? time(p.get("time")) : new double[]{s[0] + Json.num(p.get("durationMinutesOffsetFromStartTime")) * 60, o};
            if (t != null) b.point(t[0], (int) t[1], pll(p.get("point")));
        }
    }

    private static double km(double m, double[] p, double[] q) { double k = round(m / 1000, 3); return k > 0 ? k : round(dist(p[0], p[1], q[0], q[1]), 3); }

    private static void raw(Object item, Batch b) {
        Map<String, Object> p = Json.map(Json.map(item).get("position"));
        if (p.isEmpty() || Json.num(p.get("accuracyMeters")) > 100) return;
        double[] t = time(p.get("timestamp"));
        if (t != null) b.point(t[0], (int) t[1], pll(p));
    }

    private static Object or(Object a, Object b) { return a != null ? a : b; }

    private static void semantic(Object item, Batch b) {
        Map<String, Object> x = Json.map(item), v = Json.map(x.get("placeVisit")), a = Json.map(x.get("activitySegment"));
        Map<String, Object> d = Json.map((v.isEmpty() ? a : v).get("duration"));
        double[] s = time(or(d.get("startTimestamp"), d.get("startTimestampMs"))), e = time(or(d.get("endTimestamp"), d.get("endTimestampMs")));
        if (s == null || e == null) return;
        int o = offOf(s);
        if (!v.isEmpty()) {
            Map<String, Object> loc = Json.map(v.get("location"));
            double[] ll = e7(loc);
            if (ll == null) ll = e7(v, "centerLatE7", "centerLngE7");
            if (ll != null) b.seg(s, e, o, false, "k", "v", "la", ll[0], "lo", ll[1], "pid", loc.get("placeId"), "nm", loc.get("name"),
                "ad", Json.str(loc.get("address")).replace("\n", ", "), "ty", type(loc.get("semanticType")));
        } else {
            double[] p = e7(a.get("startLocation")), q = e7(a.get("endLocation"));
            List<Object> rp = Json.list(Json.map(a.get("simplifiedRawPath")).get("points")), way = Json.list(Json.map(a.get("waypointPath")).get("waypoints"));
            for (Object i : rp) {
                double[] t = time(or(Json.map(i).get("timestamp"), Json.map(i).get("timestampMs")));
                if (t != null) b.point(t[0], (int) t[1], e7(i, "latE7", "lngE7"));
            }
            if (rp.isEmpty()) for (int i = 0; i < way.size(); i++) b.point(s[0] + (e[0] - s[0]) * (i + 1) / (way.size() + 1), o, e7(way.get(i), "latE7", "lngE7"));
            if (p != null && q != null) b.seg(s, e, o, false, "k", "a", "la", p[0], "lo", p[1], "la2", q[0], "lo2", q[1], "m", mode(a.get("activityType")),
                "km", km(Json.num(or(a.get("distance"), Json.map(a.get("waypointPath")).get("distanceMeters"))), p, q));
        }
    }

    private static void record(Object item, Batch b) {
        Map<String, Object> r = Json.map(item);
        if (Json.num(r.get("accuracy")) > 200) return;
        double[] t = time(or(r.get("timestamp"), r.get("timestampMs")));
        if (t != null) b.point(t[0], (int) t[1], e7(r));
    }

    private static void gpx(InputStream in, final Batch b) throws IOException {
        try {
            SAXParserFactory f = SAXParserFactory.newInstance();
            f.setNamespaceAware(true);
            f.newSAXParser().parse(in, new DefaultHandler() {
                double[] ll;
                StringBuilder t;
                @Override public org.xml.sax.InputSource resolveEntity(String a, String s) { return new org.xml.sax.InputSource(new java.io.StringReader("")); }
                @Override public void startElement(String u, String n, String q, Attributes a) {
                    if (n.equals("trkpt") || n.equals("rtept")) ll = ok(Json.num(a.getValue("lat")), Json.num(a.getValue("lon")));
                    else if (n.equals("time") && ll != null) t = new StringBuilder();
                }
                @Override public void characters(char[] c, int s, int l) { if (t != null) t.append(c, s, l); }
                @Override public void endElement(String u, String n, String q) {
                    if (n.equals("time") && t != null) { double[] x = time(t.toString()); if (x != null) b.point(x[0], (int) x[1], ll); t = null; }
                    else if (n.equals("trkpt") || n.equals("rtept")) ll = null;
                }
            });
        } catch (SAXException | javax.xml.parsers.ParserConfigurationException e) { throw new FormatError("Soubor GPX je poškozený."); }
    }

    /** Přečte export; size slouží jen k odhadu průběhu. */
    static TreeMap<Integer, Day> parse(InputStream src, final long size, final Progress pr) throws IOException {
        final long[] read = {0};
        BufferedInputStream in = new BufferedInputStream(new java.io.FilterInputStream(src) {
            @Override public int read(byte[] b, int o, int l) throws IOException { int k = super.read(b, o, l); if (k > 0) read[0] += k; return k; }
        }, 1 << 16);
        in.mark(8);
        int c;
        do c = in.read(); while (c == 0xEF || c == 0xBB || c == 0xBF);
        in.reset();
        Batch b = new Batch();
        if (c == '<') gpx(in, b);
        else {
            try {
                Json j = new Json(new InputStreamReader(in, StandardCharsets.UTF_8));
                boolean known = false;
                int n = 0;
                if (j.peek() == '[') {
                    j.open('[');
                    known = true;
                    for (Object v = j.item(true); v != Json.END; v = j.item(false)) { device(v, b); if (++n % 500 == 0) pr.at(size > 0 ? (double) read[0] / size : 0); }
                } else {
                    j.open('{');
                    for (String k = j.key(true); k != null; k = j.key(false)) {
                        int t = k.equals("semanticSegments") ? 1 : k.equals("rawSignals") ? 2 : k.equals("timelineObjects") ? 3 : k.equals("locations") ? 4 : 0;
                        if (t == 0 || j.peek() != '[') { j.value(); continue; }
                        known = true;
                        j.open('[');
                        for (Object v = j.item(true); v != Json.END; v = j.item(false)) {
                            if (t == 1) device(v, b); else if (t == 2) raw(v, b); else if (t == 3) semantic(v, b); else record(v, b);
                            if (++n % 500 == 0) pr.at(size > 0 ? (double) read[0] / size : 0);
                        }
                    }
                }
                if (!known) throw new FormatError("V souboru není historie polohy z Google Map.");
            } catch (Json.Bad e) { throw new FormatError("Soubor JSON je poškozený nebo neúplný."); }
        }
        if (b.empty()) throw new FormatError("V souboru není žádná poloha.");
        return b.days();
    }

    // ---------------------------------------------------------------- skládání dne
    private static void move(List<Object> pts, int a, int z, int flag, List<Map<String, Object>> out) {
        double km = 0;
        for (int x = a; x < z; x++) km += dist(p(pts.get(x), 1), p(pts.get(x), 2), p(pts.get(x + 1), 1), p(pts.get(x + 1), 2));
        long s = (long) p(pts.get(a), 0), e = (long) p(pts.get(z), 0);
        if (e <= s || km < .1) return;
        double v = km / ((e - s) / 3600.0);
        String m = flag == 2 ? "other" : v < 7 ? "walk" : v < 20 && km < 40 ? "bike" : v > 260 && km > 150 ? "plane" : "car";
        out.add(Json.obj("k", "a", "s", s, "e", e, "la", p(pts.get(a), 1), "lo", p(pts.get(a), 2), "la2", p(pts.get(z), 1), "lo2", p(pts.get(z), 2), "m", m, "km", round(km, 3), "g", (long) flag));
    }

    /** Ze samotných bodů odhadne zastávky (10 minut do 150 m) a přesuny mezi nimi. */
    static List<Map<String, Object>> derive(List<Object> pts, int flag) {
        List<Map<String, Object>> segs = new ArrayList<>();
        int i = 0, n = pts.size(), last = -1;
        while (i < n) {
            int j = i;
            double la = p(pts.get(i), 1), lo = p(pts.get(i), 2);
            while (j + 1 < n && dist(la, lo, p(pts.get(j + 1), 1), p(pts.get(j + 1), 2)) < .15) {
                j++;
                int c = j - i + 1;
                la += (p(pts.get(j), 1) - la) / c;
                lo += (p(pts.get(j), 2) - lo) / c;
            }
            long a = (long) p(pts.get(i), 0), z = (long) p(pts.get(j), 0);
            if (z - a >= 600 || flag == 2) {
                if (last >= 0) move(pts, last, i, flag, segs);
                segs.add(Json.obj("k", "v", "s", a, "e", Math.max(z, a + 60), "la", round(la, 6), "lo", round(lo, 6), "g", (long) flag));
                last = j;
                i = j + 1;
            } else { if (last < 0) last = i; i++; }
        }
        if (last >= 0 && last < n - 1 && flag == 1) move(pts, last, n - 1, flag, segs);
        return segs;
    }

    static List<Object> clean(List<Object> pts) {
        List<Object> out = new ArrayList<>();
        for (Object p : pts) {
            if (!out.isEmpty()) {
                Object q = out.get(out.size() - 1);
                double dt = p(p, 0) - p(q, 0);
                if (dt <= 0 || dist(p(q, 1), p(q, 2), p(p, 1), p(p, 2)) > .3 + dt / 3) continue;
            }
            out.add(p);
        }
        return out;
    }

    private static final Comparator<Map<String, Object>> ORDER = new Comparator<Map<String, Object>>() {
        public int compare(Map<String, Object> a, Map<String, Object> b) { int c = Long.compare(l(a, "s"), l(b, "s")); return c != 0 ? c : Long.compare(l(a, "e"), l(b, "e")); }
    };

    /** Sloučí dvě verze jedné vrstvy. Novější úsek nahradí starší, se kterým se překrývá; nic dalšího se neztrácí. */
    static Day base(Day old, Day neu, boolean own) {
        List<Map<String, Object>> uniq = new ArrayList<>(), keep = new ArrayList<>();
        Set<String> seen = new HashSet<>();
        for (Map<String, Object> g : neu.segs) if (g(g) == 0 && seen.add(g.get("k") + "|" + l(g, "s") + "|" + l(g, "e"))) uniq.add(new LinkedHashMap<>(g));
        for (Map<String, Object> g : old.segs) {
            if (g(g) != 0) continue;
            long lim = own ? Math.min(60, (l(g, "e") - l(g, "s")) / 2) : 60;
            Map<String, Object> r = null;
            for (Map<String, Object> x : uniq) if (over(g, x) > lim) { r = x; break; }
            if (r == null) keep.add(g);
            else if (!own && "v".equals(r.get("k")) && "v".equals(g.get("k")))
                for (String f : new String[]{"nm", "ad", "pid", "ty"}) if (g.get(f) != null && r.get(f) == null) r.put(f, g.get(f));
        }
        Day out = new Day();
        out.segs.addAll(keep);
        out.segs.addAll(uniq);
        Collections.sort(out.segs, ORDER);
        TreeMap<Long, Object> pts = new TreeMap<>();
        for (Object p : old.pts) pts.put((long) p(p, 0), p);
        for (Object p : neu.pts) pts.put((long) p(p, 0), p);
        out.pts.addAll(clean(new ArrayList<>(pts.values())));
        if (out.segs.isEmpty() && !out.pts.isEmpty() && !own) out.segs.addAll(derive(out.pts, 1));
        return out;
    }

    // ---- vrstvy dne, stejně jako v geo.py: o = zapsal telefon, i = import z Googlu, fix = opravy uživatele
    private static long over(Map<String, Object> a, Map<String, Object> b) { return Math.min(l(a, "e"), l(b, "e")) - Math.max(l(a, "s"), l(b, "s")); }

    private static Day layer(Day x, Day rec) {
        Day d = new Day();
        if (x != null) { d.segs.addAll(x.segs); d.pts.addAll(x.has ? x.pts : rec.pts); }
        return d;
    }

    private static Day[] layers(Day rec) {
        if (rec == null) return new Day[]{new Day(), new Day()};
        if (rec.o != null || rec.i != null) return new Day[]{layer(rec.o, rec), layer(rec.i, rec)};
        Day o = new Day(), i = new Day();
        boolean real = false;
        for (Map<String, Object> g : rec.segs) if (Json.num(g.get("t")) != 0) o.segs.add(g); else { i.segs.add(g); real |= g(g) == 0; }
        (!o.segs.isEmpty() && !real ? o : i).pts.addAll(rec.pts);
        return new Day[]{o, i};
    }

    private static List<Map<String, Object>> fixes(List<Map<String, Object>> a, List<Map<String, Object>> b) {
        List<Map<String, Object>> all = new ArrayList<>(a), out = new ArrayList<>();
        all.addAll(b);
        Collections.sort(all, new Comparator<Map<String, Object>>() { public int compare(Map<String, Object> x, Map<String, Object> y) { int c = Double.compare(d(y, "w"), d(x, "w")); return c != 0 ? c : ORDER.compare(x, y); } });
        next:
        for (Map<String, Object> f : all) {
            for (Map<String, Object> x : out) if (f.get("k").equals(x.get("k")) && over(f, x) * 2 >= Math.min(l(f, "e") - l(f, "s"), l(x, "e") - l(x, "s"))) continue next;
            out.add(f);
        }
        Collections.sort(out, new Comparator<Map<String, Object>>() { public int compare(Map<String, Object> x, Map<String, Object> y) { int c = ORDER.compare(x, y); return c != 0 ? c : Json.str(x.get("k")).compareTo(Json.str(y.get("k"))); } });
        return out;
    }

    private static boolean on(Object v) { return v != null && !"".equals(v) && !Boolean.FALSE.equals(v) && !(v instanceof Number && ((Number) v).doubleValue() == 0); }

    private static List<Map<String, Object>> apply(List<Map<String, Object>> segs, List<Map<String, Object>> fix) {
        List<Map<String, Object>> out = new ArrayList<>();
        for (Map<String, Object> g : segs) {
            Map<String, Object> best = null;
            long bo = 0, n = l(g, "e") - l(g, "s");
            for (Map<String, Object> f : fix) {
                long o = over(f, g);
                if (f.get("k").equals(g.get("k")) && o > bo && o * 2 >= ("a".equals(g.get("k")) ? n : Math.min(n, l(f, "e") - l(f, "s")))) { best = f; bo = o; }
            }
            if (best != null) {
                if (on(best.get("x"))) continue;
                g = new LinkedHashMap<>(g);
                g.remove("q");
                if (on(best.get("nm"))) for (String k : new String[]{"pid", "ad", "ty", "nm"}) g.remove(k);
                if (!on(best.get("n"))) { for (String k : new String[]{"m", "nm", "pid", "ad", "ty", "la", "lo", "sub"}) if (on(best.get(k))) g.put(k, best.get(k)); g.put("u", 1L); }
            }
            out.add(g);
        }
        return out;
    }

    private static List<Object> cut(List<Object> P, double a, double z) { List<Object> r = new ArrayList<>(); for (Object p : P) { double t = p(p, 0); if (t >= a && t < z) r.add(p); } return r; }

    /** Google má přednost tam, kde něco ví; mezery vyplní telefon. Body trasy se berou z podrobnějšího zdroje. */
    private static Day compose(Day o, Day i) {
        Day out = new Day();
        List<Map<String, Object>> real = new ArrayList<>();
        for (Map<String, Object> g : i.segs) if (g(g) == 0) real.add(new LinkedHashMap<>(g));
        if (o.segs.isEmpty() && o.pts.isEmpty()) { out.segs.addAll(i.segs); out.pts.addAll(i.pts); return out; }
        if (real.isEmpty()) { out.segs.addAll(o.segs); out.pts.addAll(o.pts.isEmpty() ? i.pts : o.pts); return out; }
        List<long[]> iv = new ArrayList<>(), ends = new ArrayList<>();
        for (Map<String, Object> g : real) ends.add(new long[]{l(g, "s"), l(g, "e")});
        List<long[]> by = new ArrayList<>(ends);
        Collections.sort(by, new Comparator<long[]>() { public int compare(long[] a, long[] b) { return Long.compare(a[0], b[0]); } });
        for (long[] e : by) { long[] z = iv.isEmpty() ? null : iv.get(iv.size() - 1); if (z != null && e[0] <= z[1]) z[1] = Math.max(z[1], e[1]); else iv.add(e.clone()); }
        out.segs.addAll(real);
        for (Map<String, Object> g : o.segs) {
            long s = l(g, "s"), ge = l(g, "e"), n = ge - s;
            for (int q = 0; q <= iv.size(); q++) {
                long a = q < iv.size() ? iv.get(q)[0] : ge, z = q < iv.size() ? iv.get(q)[1] : ge, e = Math.min(a, ge);
                if (e > s) {
                    long m = e - s;
                    if ("v".equals(g.get("k"))) {
                        Map<String, Object> nb = null;
                        for (int r = 0; r < real.size() && nb == null; r++) {
                            Map<String, Object> x = real.get(r);
                            if ("v".equals(x.get("k")) && (Math.abs(ends.get(r)[1] - s) <= 60 || Math.abs(ends.get(r)[0] - e) <= 60) && dist(d(x, "la"), d(x, "lo"), d(g, "la"), d(g, "lo")) < .15) nb = x;
                        }
                        if (nb != null) { nb.put("s", Math.min(l(nb, "s"), s)); nb.put("e", Math.max(l(nb, "e"), e)); }
                        else if (m >= 300 || m == n) out.segs.add(piece(g, s, e));
                    } else if (m * 10 >= n * 6) { Map<String, Object> x = piece(g, s, e); x.put("km", round(d(g, "km") * m / n, 3)); out.segs.add(x); }
                }
                s = Math.max(s, z);
            }
        }
        Collections.sort(out.segs, ORDER);
        TreeMap<Long, Object> pts = new TreeMap<>();
        double at = -1e18;
        for (int q = 0; q <= iv.size(); q++) {
            double a = q < iv.size() ? iv.get(q)[0] : 1e18;
            List<Object> c = cut(o.pts, at, a);
            for (Object p : c.isEmpty() ? cut(i.pts, at, a) : c) pts.put((long) p(p, 0), p);
            if (q < iv.size()) at = iv.get(q)[1];
        }
        for (long[] e : ends) { List<Object> x = cut(o.pts, e[0], e[1]), y = cut(i.pts, e[0], e[1]); for (Object p : x.size() * 2 > y.size() * 3 ? x : y) pts.put((long) p(p, 0), p); }
        out.pts.addAll(clean(new ArrayList<>(pts.values())));
        return out;
    }

    private static Map<String, Object> piece(Map<String, Object> g, long s, long e) { Map<String, Object> x = new LinkedHashMap<>(g); x.put("s", s); x.put("e", e); return x; }

    private static Day build(Day o, Day i, List<Map<String, Object>> fix) {
        boolean hasO = !o.segs.isEmpty() || !o.pts.isEmpty();
        if (hasO) { Day x = new Day(); for (Map<String, Object> g : i.segs) if (g(g) != 2) x.segs.add(g); x.pts.addAll(i.pts); i = x; }
        boolean hasI = !i.segs.isEmpty() || !i.pts.isEmpty();
        Day c = compose(o, i), r = new Day();
        r.segs.addAll(apply(c.segs, fix));
        r.pts.addAll(c.pts);
        r.fix.addAll(fix);
        if (hasO && hasI) { o.has = i.has = true; r.o = o; r.i = i; }
        else if (!fix.isEmpty()) { Day x = new Day(); x.has = false; x.segs.addAll((hasO ? o : i).segs); if (hasO) r.o = x; else r.i = x; }
        return r;
    }

    private static boolean plain(Day d) {
        if (d == null) return true;
        if (d.o != null || d.i != null || !d.fix.isEmpty()) return false;
        for (Map<String, Object> g : d.segs) if (Json.num(g.get("t")) != 0) return false;
        return true;
    }

    /** Přidá ke dni nová data ze souboru, z cloudu nebo z telefonu. */
    static Day merge(Day old, Day neu) {
        if (plain(old) && plain(neu)) return base(old == null ? new Day() : old, neu, false);
        Day[] a = layers(old), b = layers(neu);
        Day i = base(a[1], b[1], false);
        if (i.segs.isEmpty()) i = b[1].segs.isEmpty() ? a[1] : b[1];          // zastávky podle fotek
        return build(base(a[0], b[0], true), i, fixes(old == null ? new ArrayList<Map<String, Object>>() : old.fix, neu.fix));
    }

    /** Den s jednou opravou navíc. */
    static Day fixed(Day rec, Map<String, Object> f) { Day[] l = layers(rec); return build(l[0], l[1], fixes(rec.fix, Collections.singletonList(f))); }

    static Map<String, Object> summary(int d, Day rec) {
        long a = (long) d * DAY, z = a + DAY;
        double km = 0;
        Map<String, Object> modes = new LinkedHashMap<>();
        List<Object> visits = new ArrayList<>(), ask = new ArrayList<>();
        for (Map<String, Object> g : rec.segs) {
            long s = Math.max(a, l(g, "s")), e = Math.min(z, l(g, "e"));
            if (e <= s) continue;
            if ("a".equals(g.get("k"))) {
                double k = l(g, "s") >= a ? d(g, "km") : 0;
                km += k;
                String mo = g.get("m") == null ? "other" : Json.str(g.get("m"));
                List<Object> m = Json.list(modes.get(mo));
                modes.put(mo, m.isEmpty() ? Json.arr(round(k, 3), e - s) : Json.arr(round(Json.num(m.get(0)) + k, 3), Json.lng(m.get(1)) + e - s));
                if (on(g.get("q")) && l(g, "s") >= a) { Map<String, Object> q = new LinkedHashMap<>(); for (String f : new String[]{"s", "e", "la", "lo", "la2", "lo2", "m", "km"}) q.put(f, g.get(f)); ask.add(q); }
            } else {
                Map<String, Object> v = new LinkedHashMap<>();
                for (String f : new String[]{"la", "lo", "pid", "nm", "ad", "ty", "g", "t", "u", "q", "sub"}) if (on(g.get(f))) v.put(f, g.get(f));
                v.put("s", s);
                v.put("e", e);
                visits.add(v);
            }
        }
        Map<String, Object> r = Json.obj("km", round(km, 2), "m", modes, "v", visits, "p", (long) rec.pts.size());
        if (!ask.isEmpty()) r.put("q", ask);
        return r;
    }

    /** Trasa dne; i = pořadí úseku, -1 = mezera vyplněná jen body. */
    static List<Object> track(int d, Day rec) {
        long a = (long) d * DAY, z = a + DAY, used = 0;
        List<Object> out = new ArrayList<>(), P = rec.pts;
        for (int i = 0; i < rec.segs.size(); i++) {
            Map<String, Object> g = rec.segs.get(i);
            long s = Math.max(a, l(g, "s")), e = Math.min(z, l(g, "e"));
            if (e <= s) continue;
            if (s - used > 120 && !out.isEmpty()) {
                List<Object> gap = between(P, used, s, true), prev = Json.list(Json.map(out.get(out.size() - 1)).get("pts"));
                if (!gap.isEmpty()) {
                    Object q = prev.get(prev.size() - 1);
                    gap.add(0, Json.arr(used, p(q, 1), p(q, 2)));
                    gap.add(Json.arr(s, d(g, "la"), d(g, "lo")));
                    out.add(Json.obj("i", -1L, "k", "a", "m", "other", "pts", gap));
                }
            }
            List<Object> pts;
            if ("v".equals(g.get("k"))) pts = Json.arr(Json.arr(s, d(g, "la"), d(g, "lo")), Json.arr(e, d(g, "la"), d(g, "lo")));
            else {
                pts = between(P, s, e, false);
                if (l(g, "s") >= a || pts.isEmpty()) pts.add(0, Json.arr(s, d(g, "la"), d(g, "lo")));
                if (l(g, "e") <= z || pts.size() < 2) pts.add(Json.arr(e, d(g, "la2"), d(g, "lo2")));
            }
            out.add(Json.obj("i", (long) i, "k", g.get("k"), "m", Json.str(g.get("m")), "pts", pts));
            used = Math.max(used, e);
        }
        return out;
    }

    private static List<Object> between(List<Object> P, long s, long e, boolean incl) {
        List<Object> r = new ArrayList<>();
        for (Object p : P) { double t = p(p, 0); if (t > s && (t < e || incl && t == e)) r.add(p); }
        return r;
    }

    /** Zředí trasu pro pohled na celý rok: krátká po 120 m, dlouhá nejvýš asi 40 bodů. */
    static List<Object> thin(List<Object> pts) {
        double sum = 0;
        for (int i = 1; i < pts.size(); i++) sum += dist(p(pts.get(i - 1), 1), p(pts.get(i - 1), 2), p(pts.get(i), 1), p(pts.get(i), 2));
        double step = Math.max(.12, sum / 40);
        Object last = pts.get(0);
        List<Object> out = Json.arr(last);
        for (int i = 1; i < pts.size() - 1; i++) { Object q = pts.get(i); if (dist(p(last, 1), p(last, 2), p(q, 1), p(q, 2)) >= step) out.add(last = q); }
        out.add(pts.get(pts.size() - 1));
        return out;
    }

    static String iso(long d) { return java.time.LocalDate.ofEpochDay(d).toString(); }

    interface Namer { String of(Map<String, Object> g); }

    static String toGpx(int d, Day rec, Namer name) {
        StringBuilder o = new StringBuilder("<?xml version=\"1.0\" encoding=\"UTF-8\"?>\n<gpx version=\"1.1\" creator=\"Časová osa\" xmlns=\"http://www.topografix.com/GPX/1/1\">\n");
        List<Object> tr = track(d, rec);
        for (Object x : tr) {
            Map<String, Object> t = Json.map(x);
            if (!"v".equals(t.get("k"))) continue;
            Object p = Json.list(t.get("pts")).get(0);
            o.append("<wpt lat=\"").append(p(p, 1)).append("\" lon=\"").append(p(p, 2)).append("\"><name>")
                .append(name.of(rec.segs.get((int) l(t, "i"))).replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;")).append("</name></wpt>\n");
        }
        o.append("<trk><name>").append(iso(d)).append("</name><trkseg>\n");
        for (Object x : tr) for (Object p : Json.list(Json.map(x).get("pts"))) {
            long w = (long) p(p, 0);
            o.append("<trkpt lat=\"").append(p(p, 1)).append("\" lon=\"").append(p(p, 2)).append("\"><time>").append(Instant.ofEpochSecond(w - localOff(w))).append("</time></trkpt>\n");
        }
        return o.append("</trkseg></trk></gpx>").toString();
    }
}
