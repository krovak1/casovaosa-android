package cz.marek.casovaosa;

import java.io.IOException;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Random;
import java.util.TreeMap;

/** Vymyšlených pár týdnů v Brně a okolí, aby šlo aplikaci vyzkoušet bez vlastních dat. */
final class Demo {
    private static final Object[][] P = {{"home", 49.2246, 16.5820, "Domov", "HOME"}, {"work", 49.1700, 16.6060, "Práce", "WORK"}, {"cafe", 49.1951, 16.6085, "Kavárna u náměstí", null},
        {"park", 49.2070, 16.6070, "Lužánky", null}, {"dam", 49.2560, 16.5160, "Brněnská přehrada", null}, {"shop", 49.1880, 16.6140, "Nákup", null},
        {"lednice", 48.8020, 16.8050, "Lednice", null}, {"mikulov", 48.8060, 16.6380, "Mikulov", null}};

    private static Object[] place(String k) { for (Object[] p : P) if (p[0].equals(k)) return p; throw new IllegalArgumentException(k); }

    private static double speed(String m) { return m.equals("walk") ? 4.8 : m.equals("bike") ? 16 : m.equals("car") ? 42 : 19; }

    static void fill(Store db) throws IOException {
        Random r = new Random(7);
        TreeMap<Integer, Geo.Day> days = new TreeMap<>();
        List<Photos.Pic> pics = new ArrayList<>();
        double now = Store.now();
        int today = (int) Math.floorDiv((long) (now + Geo.localOff(now)), (long) Geo.DAY);
        for (int d = today - 380; d < today; d++) {
            if (d == today - 330) d = today - 75;
            int wd = (d + 3) % 7;
            List<Object[]> plan = new ArrayList<>();
            String[] fun = {"shop", "cafe", "park"}, go = {"tram", "car", "walk"};
            if (wd < 5) {
                plan.add(new Object[]{"home", 7.2, ""});
                plan.add(new Object[]{"work", 15.6, r.nextInt(3) < 2 ? "car" : "tram"});
                if (r.nextDouble() < .7) plan.add(new Object[]{fun[r.nextInt(3)], 17.4 + r.nextDouble(), go[r.nextInt(3)]});
                plan.add(new Object[]{"home", 24.0, r.nextDouble() < .6 ? "car" : "tram"});
            } else if (wd == 5) {
                plan.add(new Object[]{"home", 9.2, ""});
                plan.add(new Object[]{r.nextBoolean() ? "dam" : "park", 12.5, "bike"});
                plan.add(new Object[]{"cafe", 14.2, "bike"});
                plan.add(new Object[]{"home", 24.0, "bike"});
            } else if (r.nextDouble() < .6) {
                plan.add(new Object[]{"home", 8.6, ""});
                plan.add(new Object[]{"mikulov", 12.6, "car"});
                plan.add(new Object[]{"lednice", 16.4, "car"});
                plan.add(new Object[]{"home", 24.0, "car"});
            } else {
                plan.add(new Object[]{"home", 13.0, ""});
                plan.add(new Object[]{"park", 15.2, "walk"});
                plan.add(new Object[]{"home", 24.0, "walk"});
            }
            long t0 = (long) d * Geo.DAY, t = 0;
            Geo.Day day = new Geo.Day();
            Object[] prev = null;
            for (Object[] x : plan) {
                Object[] p = place((String) x[0]);
                double la = (Double) p[1], lo = (Double) p[2], until = (Double) x[1];
                if (prev != null) {
                    double a = (Double) prev[1], b = (Double) prev[2], air = Geo.dist(a, b, la, lo), km = air * 1.25;
                    long e = t + (long) (km / speed((String) x[2]) * 3600) + 240;
                    int n = Math.max(6, (int) (air * 3));
                    double p1 = 1.5 + r.nextDouble() * 1.5, p2 = 4 + r.nextDouble() * 3, amp = air / 111 * .09;
                    for (int i = 1; i < n; i++) {
                        double f = (double) i / n, w = Math.sin(f * Math.PI) * (Math.sin(f * p1 * 3) + .4 * Math.sin(f * p2 * 4)) * amp;
                        day.pts.add(Json.arr(t0 + t + (long) ((e - t) * f), Geo.round(a + (la - a) * f + w, 6), Geo.round(b + (lo - b) * f - w * 1.3, 6)));
                    }
                    day.segs.add(Json.obj("k", "a", "s", t0 + t, "e", t0 + e, "la", a, "lo", b, "la2", la, "lo2", lo, "m", x[2], "km", Geo.round(km, 2)));
                    t = e;
                }
                long end = until == 24 ? Geo.DAY : Math.max(t + 1500, (long) (until * 3600 + r.nextDouble() * 1200 - 600));
                Map<String, Object> v = Json.obj("k", "v", "s", t0 + t, "e", t0 + end, "la", la, "lo", lo, "pid", "demo-" + p[0], "nm", p[3]);
                if (p[4] != null) v.put("ty", p[4]);
                day.segs.add(v);
                if (!"home work shop".contains((String) p[0])) for (int k = 1 + r.nextInt(4); k > 0; k--) {
                    Photos.Pic q = new Photos.Pic("demo:" + d + "-" + p[0] + "-" + k, p[3] + " " + k, false, Json.obj());
                    q.w = t0 + t + (long) ((end - t) * r.nextDouble());
                    q.la = la + r.nextDouble() * .004 - .002;
                    q.lo = lo + r.nextDouble() * .006 - .003;
                    pics.add(q);
                }
                t = end;
                prev = p;
            }
            days.put(d, day);
        }
        db.addDays(days, new Geo.Progress() { public void at(double f) { } });
        db.setPhotos("demo", pics);
        db.set("demo", true);
    }

    static String picture(String id) {
        Random h = new Random(id.hashCode() * 31L);
        String sky = new String[]{"#7dd3fc", "#fdba74", "#a5b4fc", "#93c5fd", "#fca5a5"}[h.nextInt(5)];
        int c = h.nextInt(4), y1 = 150 + h.nextInt(60), y2 = 120 + h.nextInt(70), y3 = 230 + h.nextInt(40);
        String a = new String[]{"#166534", "#3f6212", "#0f766e", "#1e3a5f"}[c], b = new String[]{"#22c55e", "#84cc16", "#14b8a6", "#3b82f6"}[c];
        return "<svg xmlns=\"http://www.w3.org/2000/svg\" viewBox=\"0 0 400 300\" width=\"400\" height=\"300\"><rect width=\"400\" height=\"300\" fill=\"" + sky + "\"/><circle cx=\"" + (60 + h.nextInt(260))
            + "\" cy=\"" + (50 + h.nextInt(50)) + "\" r=\"26\" fill=\"#fff7d6\"/><path d=\"M0 " + y1 + "Q100 " + y2 + " 200 " + y1 + "T400 " + y2 + "V300H0Z\" fill=\"" + a
            + "\"/><path d=\"M0 " + y3 + "Q130 " + (y3 - 50) + " 260 " + y3 + "T400 " + (y3 - 20) + "V300H0Z\" fill=\"" + b + "\"/></svg>";
    }
}
