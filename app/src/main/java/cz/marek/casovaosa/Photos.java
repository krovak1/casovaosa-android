package cz.marek.casovaosa;

import java.io.File;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.time.DateTimeException;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.HashMap;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/** Čas a poloha fotek: EXIF, název souboru, údaje z OneDrivu. */
final class Photos {
    static final class Pic {
        String id, name;
        final boolean video;
        final Map<String, Object> ref;
        Long w;
        Double la, lo;
        Object taken;
        boolean head;

        Pic(String id, String name, boolean video, Map<String, Object> ref) { this.id = id; this.name = name; this.video = video; this.ref = ref; }
    }

    private static final Pattern NAME = Pattern.compile("(?<!\\d)((?:19|20)\\d\\d)[-_. ]?(\\d\\d)[-_. ]?(\\d\\d)[-_. T]{0,3}(\\d\\d)[-_.:h]?(\\d\\d)[-_.:m]?(\\d\\d)");
    private static final Pattern EXIF = Pattern.compile("(\\d{4}):(\\d\\d):(\\d\\d)[ T](\\d\\d):(\\d\\d):(\\d\\d)");
    private static final Pattern SHOT = Pattern.compile("^(screenshot|snímek obrazovky|screen[ _-]).*", Pattern.CASE_INSENSITIVE | Pattern.UNICODE_CASE);

    private static Long wall(Matcher m) {
        int[] v = new int[6];
        for (int i = 0; i < 6; i++) v[i] = Integer.parseInt(m.group(i + 1));
        if (v[0] < 1970) return null;
        try { return LocalDateTime.of(v[0], v[1], v[2], v[3], v[4], Math.min(v[5], 59)).toEpochSecond(ZoneOffset.UTC); } catch (DateTimeException e) { return null; }
    }

    static boolean pixel(String n) { return n.toUpperCase(Locale.ROOT).startsWith("PXL_"); }

    static Long fromName(String n) {
        Matcher m = NAME.matcher(n);
        Long w = m.find() ? wall(m) : null;
        return w != null && pixel(n) ? Long.valueOf(w + Geo.localOff(w)) : w;
    }

    /** Ze začátku souboru vrátí {místní čas, la, lo}, chybějící údaj je null. */
    static Object[] exif(byte[] b) {
        for (int i = 0; i + 14 < b.length; i++)
            if (b[i] == 'E' && b[i + 1] == 'x' && b[i + 2] == 'i' && b[i + 3] == 'f' && b[i + 4] == 0 && b[i + 5] == 0) { Object[] r = tiff(b, i + 6); if (r != null) return r; }
        Object[] r = b.length > 8 && (b[0] == 'I' && b[1] == 'I' && b[2] == 42 || b[0] == 'M' && b[1] == 'M' && b[3] == 42) ? tiff(b, 0) : null;
        return r != null ? r : new Object[3];
    }

    private static long u(byte[] b, int p, int n, boolean le) {
        if (p < 0 || p + n > b.length) throw new IndexOutOfBoundsException();
        long v = 0;
        for (int i = 0; i < n; i++) v = v << 8 | b[le ? p + n - 1 - i : p + i] & 255;
        return v;
    }

    private static final int[] SIZE = {0, 1, 1, 2, 4, 8, 0, 1, 0, 4, 8};

    private static Map<Integer, Object> ifd(byte[] b, int t, long off, boolean le) {
        Map<Integer, Object> m = new HashMap<>();
        try {
            if (off > b.length) return m;
            int o = t + (int) off, n = (int) Math.min(300, u(b, o, 2, le));
            for (int k = 0; k < n; k++) {
                int p = o + 2 + 12 * k, tag = (int) u(b, p, 2, le), typ = (int) u(b, p + 2, 2, le);
                long c = u(b, p + 4, 4, le);
                if (typ >= SIZE.length || c > 200 || SIZE[typ] * c == 0 || SIZE[typ] * c > 200) continue;
                int ln = (int) (SIZE[typ] * c);
                long q = ln <= 4 ? p + 8 : t + u(b, p + 8, 4, le);
                if (q + ln > b.length) continue;
                if (typ == 2) { String s = new String(b, (int) q, ln, StandardCharsets.ISO_8859_1); int z = s.indexOf(0); m.put(tag, z < 0 ? s : s.substring(0, z)); }
                else if (typ == 3 || typ == 4) m.put(tag, u(b, (int) q, SIZE[typ], le));
                else if (typ == 5) {
                    double[] v = new double[(int) c];
                    for (int i = 0; i < c; i++) { long d = u(b, (int) q + 8 * i + 4, 4, le); v[i] = d == 0 ? 0 : (double) u(b, (int) q + 8 * i, 4, le) / d; }
                    m.put(tag, v);
                }
            }
        } catch (IndexOutOfBoundsException ignored) { }
        return m;
    }

    private static Object[] tiff(byte[] b, int t) {
        if (t + 8 > b.length || !(b[t] == 'I' && b[t + 1] == 'I' || b[t] == 'M' && b[t + 1] == 'M')) return null;
        boolean le = b[t] == 'I';
        Map<Integer, Object> a = ifd(b, t, u(b, t + 4, 4, le), le), none = new HashMap<>();
        Map<Integer, Object> e = a.get(0x8769) instanceof Long ? ifd(b, t, (Long) a.get(0x8769), le) : none, g = a.get(0x8825) instanceof Long ? ifd(b, t, (Long) a.get(0x8825), le) : none;
        Object d = e.get(0x9003) != null ? e.get(0x9003) : e.get(0x9004) != null ? e.get(0x9004) : a.get(0x0132);
        Object[] r = new Object[3];
        Matcher m = EXIF.matcher("" + d);
        if (m.lookingAt()) r[0] = wall(m);
        if (g.get(2) instanceof double[] && g.get(4) instanceof double[] && ((double[]) g.get(2)).length == 3 && ((double[]) g.get(4)).length == 3) {
            double[] x = (double[]) g.get(2), y = (double[]) g.get(4);
            double la = x[0] + x[1] / 60 + x[2] / 3600, lo = y[0] + y[1] / 60 + y[2] / 3600;
            double[] ll = Geo.ok("S".equals(g.get(1)) ? -la : la, "W".equals(g.get(3)) ? -lo : lo);
            if (ll != null) { r[1] = ll[0]; r[2] = ll[1]; }
        }
        return r;
    }

    static final class Found { final List<Pic> items = new ArrayList<>(); int skipped; }

    /** Doplní čas; jestli OneDrive vydává místní čas za UTC, se pozná z fotek, které mají čas i v názvu. */
    static Found finish(List<Pic> items) {
        int vote = 0;
        for (Pic p : items) if (p.taken != null && !pixel(p.name)) {
            Long n = fromName(p.name);
            double[] t = Geo.time(p.taken);
            if (n != null && t != null) vote += (Math.abs(n - t[0]) < 90 ? 1 : 0) - (Math.abs(n - t[0] - Geo.localOff(t[0])) < 90 ? 1 : 0);
        }
        Found f = new Found();
        for (Pic p : items) {
            if (p.w == null) p.w = fromName(p.name);
            if (p.w == null && p.taken != null) { double[] t = Geo.time(p.taken); if (t != null) p.w = (long) (vote > 0 ? t[0] : t[0] + Geo.localOff(t[0])); }
            if (p.w == null || SHOT.matcher(p.name).matches()) { f.skipped++; continue; }
            double[] ll = p.la != null && p.lo != null ? Geo.ok(p.la, p.lo) : null;
            p.la = ll == null ? null : (Double) ll[0];
            p.lo = ll == null ? null : (Double) ll[1];
            f.items.add(p);
        }
        return f;
    }

    static Found scanCloud(final Cloud c, String path, final Map<String, Object> job, final AtomicBoolean cancel, File cacheDir) throws IOException {
        final AtomicInteger found = new AtomicInteger(), done = new AtomicInteger();
        List<Pic> items = c.photos(path, new Cloud.Tick() { public void hit() { job.put("found", (long) found.incrementAndGet()); } }, cancel);
        final List<Pic> need = new ArrayList<>();
        for (Pic p : items) if (p.head && !p.video && !SHOT.matcher(p.name).matches()) need.add(p);
        if (!need.isEmpty()) {
            File cf = new File(cacheDir, "exif-" + c.id + ".json");
            final Map<String, Object> cache = new ConcurrentHashMap<>();
            try { cache.putAll(Json.map(Json.parse(Conf.read(cf)))); } catch (IOException ignored) { }
            final AtomicInteger errors = new AtomicInteger();
            final IOException[] last = {null};
            job.put("read", (long) need.size());
            ExecutorService ex = Executors.newFixedThreadPool(6);
            for (final Pic p : need) ex.execute(new Runnable() { public void run() {
                String k = p.ref.get("id") + ":" + p.ref.get("hash");
                if (!cache.containsKey(k) && !cancel.get() && errors.get() < 50) {
                    try { cache.put(k, Json.arr(exif(c.head(p.ref)))); } catch (IOException | RuntimeException e) { errors.incrementAndGet(); last[0] = e instanceof IOException ? (IOException) e : new IOException(e); }
                }
                List<Object> r = Json.list(cache.get(k));
                if (r.size() == 3) { p.w = r.get(0) == null ? null : (Long) Json.lng(r.get(0)); p.la = r.get(1) == null ? null : (Double) Json.num(r.get(1)); p.lo = r.get(2) == null ? null : (Double) Json.num(r.get(2)); }
                job.put("done", (long) done.incrementAndGet());
            } });
            ex.shutdown();
            try { ex.awaitTermination(12, TimeUnit.HOURS); } catch (InterruptedException e) { cancel.set(true); }
            Conf.write(cf, Json.write(new HashMap<>(cache)));
            Cloud.stop(cancel);
            if (errors.get() >= 50) throw last[0];         // radši nechat dosavadní fotky, než je přepsat neúplným seznamem
        }
        return finish(items);
    }
}
