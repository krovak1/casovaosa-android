package cz.marek.casovaosa;

import java.util.*;

/**
 * Napodobený telefon: chodí po zadané trase a dává sledování jen to, co by dal opravdový.
 * way = [[čas UTC, la, lo, uvnitř budovy, kroky za sekundu, cuká se]…], mezi body se plynule přechází.
 */
final class Chodec {
    static Object go(Track t, Map<String, Object> a) {
        List<Object> w = Json.list(a.get("way"));
        Random r = new Random(Json.lng(a.get("seed")));
        long from = (long) at(w, 0, 0), to = (long) at(w, w.size() - 1, 0), gps = 0, lastG = 0, lastN = 0, on = 0, off = 0, starts = 0, pulse = from;
        double steps = 1000;
        boolean dead = false;
        int k = 0, want = 0;
        long lastT = 0;
        for (long now = from; now <= to; now += 5) {
            while (k + 2 < w.size() && at(w, k + 1, 0) <= now) k++;
            double f = Math.min(1, (now - at(w, k, 0)) / Math.max(1, at(w, k + 1, 0) - at(w, k, 0)));
            double la = at(w, k, 1) + (at(w, k + 1, 1) - at(w, k, 1)) * f, lo = at(w, k, 2) + (at(w, k + 1, 2) - at(w, k, 2)) * f;
            boolean in = at(w, k, 3) > 0, jig = at(w, k, 5) > 0;
            steps += at(w, k, 4) * 5;
            boolean go = Geo.dist(at(w, k, 1), at(w, k, 2), at(w, k + 1, 1), at(w, k + 1, 2)) > .05;
            int x = t.want(now);
            if (x == Track.GPS && want != Track.GPS) { on = now; starts++; }
            want = x;
            if (now % 60 == 0) t.steps(now, (long) steps);
            if (want == Track.GPS) {
                gps += 5;
                if (!in && now - on >= 20 && now - lastG >= Track.GPS_EVERY) { lastG = now; fix(t, now, la, lo, 4 + r.nextDouble() * 12, r, true); }
            }
            int every = want == Track.STILL ? Track.STILL_EVERY : Track.NET_EVERY;
            if (now - lastN >= every) { lastN = now; fix(t, now, la, lo, 25 + r.nextDouble() * 60, r, false); }
            if (!t.moving() && now >= t.armAfter() && (go || jig && r.nextInt(60) == 0)) t.motion(now);
            if (now - pulse >= 300) { pulse = now; t.pulse(now); }
        }
        t.flush();
        t.build(to);
        return Json.obj("gps", gps, "starts", starts, "all", to - from);
    }

    private static void fix(Track t, long now, double la, double lo, double acc, Random r, boolean gps) {
        double e = acc / 2 / 111000;
        t.fix(now, la + r.nextGaussian() * e, lo + r.nextGaussian() * e / Math.cos(Math.toRadians(la)), acc, -1, gps);
    }

    private static double at(List<Object> w, int i, int j) { return Json.num(Json.list(w.get(i)).get(j)); }
}
