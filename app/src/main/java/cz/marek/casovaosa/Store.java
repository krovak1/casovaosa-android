package cz.marek.casovaosa;

import java.io.File;
import java.io.FileInputStream;
import java.io.IOException;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;

/** Databáze ve stejném tvaru jako v programu pro počítač, takže soubor casovaosa.db je společný. */
final class Store {
    private static final String[] SCHEMA = {
        "CREATE TABLE IF NOT EXISTS days(d INTEGER PRIMARY KEY, data TEXT NOT NULL, sum TEXT NOT NULL, upd REAL NOT NULL)",
        "CREATE TABLE IF NOT EXISTS places(key TEXT PRIMARY KEY, la REAL, lo REAL, name TEXT, addr TEXT, upd REAL NOT NULL)",
        "CREATE TABLE IF NOT EXISTS photos(id TEXT PRIMARY KEY, src TEXT, w INTEGER, la REAL, lo REAL, name TEXT, ref TEXT, video INTEGER, upd REAL)",
        "CREATE INDEX IF NOT EXISTS photos_w ON photos(w)",
        "CREATE TABLE IF NOT EXISTS meta(k TEXT PRIMARY KEY, v TEXT)"};
    /** Syrové body ze sledování za posledních pár dnů; zůstávají jen v telefonu. */
    private static final String RAW = "CREATE TABLE IF NOT EXISTS raw(t INTEGER PRIMARY KEY, la REAL, lo REAL, acc REAL, sp REAL, st INTEGER, off INTEGER, h INTEGER)";
    private static final String PUT = "REPLACE INTO days VALUES(?,?,?,?)", PHOTO = "REPLACE INTO photos VALUES(?,?,?,?,?,?,?,?,?)";

    private final Sql c;
    /** Kolik cloudů mělo při posledním slučování novější seznam fotek. */
    volatile int pics;
    /** Kolik adres míst přibylo při posledním slučování. */
    volatile int addrs;
    private final Sql.Opener opener;

    Store(Sql.Opener opener, File f) { this.opener = opener; c = open(f); c.exec(RAW); }

    private Sql open(File f) { Sql s = opener.open(f); for (String q : SCHEMA) s.exec(q); return s; }

    static double now() { return System.currentTimeMillis() / 1000.0; }

    interface Tx { void run() throws IOException; }

    private synchronized void tx(Tx t) throws IOException {
        c.begin();
        boolean ok = false;
        try { t.run(); ok = true; } finally { c.end(ok); }
    }

    synchronized Object get(String k) {
        List<Object[]> r = c.query("SELECT v FROM meta WHERE k=?", k);
        try { return r.isEmpty() ? null : Json.parse((String) r.get(0)[0]); } catch (IOException e) { return null; }
    }

    synchronized void set(String k, Object v) { c.exec("REPLACE INTO meta VALUES(?,?)", k, Json.write(v)); }

    void touch() { set("dirty", now()); }

    synchronized Geo.Day day(int d) throws IOException {
        List<Object[]> r = c.query("SELECT data FROM days WHERE d=?", (long) d);
        return r.isEmpty() ? null : Geo.Day.of(Json.parse((String) r.get(0)[0]));
    }

    private static void put(Sql s, int d, Geo.Day rec, double upd) { s.exec(PUT, (long) d, Json.write(rec.json()), Json.write(Geo.summary(d, rec)), upd); }

    int addDays(final TreeMap<Integer, Geo.Day> days, final Geo.Progress pr) throws IOException {
        final int[] n = {0, 0};
        tx(new Tx() { public void run() throws IOException {
            for (Map.Entry<Integer, Geo.Day> e : days.entrySet()) {
                Geo.Day old = day(e.getKey()), rec = Geo.merge(old, e.getValue());
                if ((!rec.segs.isEmpty() || !rec.pts.isEmpty()) && (old == null || !Json.same(old.json(), rec.json()))) { put(c, e.getKey(), rec, now()); n[0]++; }
                if (++n[1] % 50 == 0) pr.at((double) n[1] / days.size());
            }
        } });
        if (n[0] > 0) touch();
        return n[0];
    }

    /** Oprava nebo odpověď uživatele: uloží se ke každému dni, kterého se úsek týká. */
    void fix(final Map<String, Object> f) throws IOException {
        tx(new Tx() { public void run() throws IOException {
            for (int d = (int) Math.floorDiv(Geo.l(f, "s"), (long) Geo.DAY); d <= Math.floorDiv(Geo.l(f, "e") - 1, (long) Geo.DAY); d++) {
                Geo.Day r = day(d);
                if (r != null) put(c, d, Geo.fixed(r, f), now());
            }
        } });
        touch();
    }

    // ---------------------------------------------------------------- sledování polohy
    synchronized void rawAdd(List<Track.P> l) {
        c.begin();
        boolean ok = false;
        try { for (Track.P p : l) c.exec("REPLACE INTO raw VALUES(?,?,?,?,?,?,?,?)", p.t, p.la, p.lo, p.acc, p.sp, p.st, (long) p.off, p.still ? 1L : 0L); ok = true; } finally { c.end(ok); }
    }

    synchronized List<Track.P> raw(long from) {
        List<Track.P> l = new ArrayList<>();
        for (Object[] r : c.query("SELECT t,la,lo,acc,sp,st,off,h FROM raw WHERE t>=? ORDER BY t", from))
            l.add(new Track.P(Json.lng(r[0]), Json.num(r[1]), Json.num(r[2]), Json.num(r[3]), Json.num(r[4]), Json.lng(r[5]), (int) Json.lng(r[6]), Json.lng(r[7]) != 0));
        return l;
    }

    synchronized void rawDrop(long before) { c.exec("DELETE FROM raw WHERE t<?", before); }

    synchronized List<Object[]> sums() { return c.query("SELECT d,sum FROM days ORDER BY d"); }

    synchronized List<Object[]> between(long a, long b) { return c.query("SELECT d,data FROM days WHERE d BETWEEN ? AND ? ORDER BY d", a, b); }

    synchronized boolean empty() { return c.query("SELECT 1 FROM days LIMIT 1").isEmpty(); }

    /** Rovnou text JSON, dnů bývají tisíce a přehledy už jsou hotové. */
    synchronized String overview() {
        StringBuilder b = new StringBuilder("{\"days\":[");
        boolean f = true;
        for (Object[] r : c.query("SELECT d,sum FROM days ORDER BY d")) { if (!f) b.append(','); f = false; b.append('[').append(r[0]).append(',').append(r[1]).append(']'); }
        b.append("],\"names\":").append(Json.write(names())).append(",\"photos\":[");
        f = true;
        for (Object[] r : c.query("SELECT id,src,w,la,lo,name,video FROM photos ORDER BY w")) { if (!f) b.append(','); f = false; Json.write(Json.arr(r), b); }
        return b.append("]}").toString();
    }

    synchronized List<Object> names() {
        List<Object> l = new ArrayList<>();
        for (Object[] r : c.query("SELECT key,la,lo,name,addr FROM places")) l.add(Json.obj("key", r[0], "la", r[1], "lo", r[2], "name", r[3], "addr", r[4]));
        return l;
    }

    synchronized String addr(String key) { List<Object[]> r = c.query("SELECT addr FROM places WHERE key=?", key); return r.isEmpty() ? "" : Json.str(r.get(0)[0]); }

    /** upd patří vlastnímu názvu: automatická adresa nesmí při slučování přebít název z jiného zařízení. */
    synchronized void name(String key, double la, double lo, String name, String addr) {
        List<Object[]> r = c.query("SELECT name,addr,upd FROM places WHERE key=?", key);
        Object n = r.isEmpty() ? "" : r.get(0)[0], a = r.isEmpty() ? "" : r.get(0)[1];
        c.exec("REPLACE INTO places VALUES(?,?,?,?,?,?)", key, la, lo, name == null ? n : name, addr == null ? a : addr, name != null ? now() : r.isEmpty() ? 0.0 : r.get(0)[2]);
        touch();
    }

    // ---------------------------------------------------------------- fotky
    void setPhotos(final String src, final List<Photos.Pic> items) throws IOException {
        tx(new Tx() { public void run() throws IOException {
            c.exec("DELETE FROM photos WHERE src=?", src);
            double t = now();
            for (Photos.Pic p : items) c.exec(PHOTO, p.id, src, p.w, p.la, p.lo, p.name, Json.write(p.ref), p.video ? 1L : 0L, t);
            photoDays();
        } });
        touch();
    }

    /** Dny bez historie polohy dostanou aspoň zastávky podle GPS z fotek. */
    private void photoDays() throws IOException {
        TreeMap<Integer, List<Object>> by = new TreeMap<>();
        for (Object[] r : c.query("SELECT w,la,lo FROM photos WHERE la IS NOT NULL ORDER BY w")) {
            int d = (int) Math.floorDiv((Long) r[0], (long) Geo.DAY);
            List<Object> l = by.get(d);
            if (l == null) by.put(d, l = new ArrayList<>());
            l.add(Json.arr(r));
        }
        Set<Integer> old = new HashSet<>(), all = new HashSet<>();
        for (Object[] r : c.query("SELECT d FROM days WHERE data LIKE '%\"g\":2%' AND data NOT LIKE '%\"fix\"%'")) old.add(((Long) r[0]).intValue());
        for (Object[] r : c.query("SELECT d FROM days")) all.add(((Long) r[0]).intValue());
        for (int d : old) if (!by.containsKey(d)) c.exec("DELETE FROM days WHERE d=?", (long) d);
        for (Map.Entry<Integer, List<Object>> e : by.entrySet()) {
            if (!old.contains(e.getKey()) && all.contains(e.getKey())) continue;
            Geo.Day x = new Geo.Day();
            x.segs.addAll(Geo.derive(Geo.clean(e.getValue()), 2));
            put(c, e.getKey(), x, now());
        }
    }

    synchronized Object[] photo(String id) {
        List<Object[]> r = c.query("SELECT src,name,ref,video FROM photos WHERE id=?", id);
        return r.isEmpty() ? null : r.get(0);
    }

    synchronized Map<String, Object> counts() {
        Map<String, Object> m = Json.obj();
        for (Object[] r : c.query("SELECT src,COUNT(*) FROM photos GROUP BY src")) m.put((String) r[0], r[1]);
        return m;
    }

    // ---------------------------------------------------------------- celek
    void wipe() throws IOException {
        tx(new Tx() { public void run() { for (String t : new String[]{"days", "places", "photos", "meta", "raw"}) c.exec("DELETE FROM " + t); } });
        synchronized (this) { c.exec("VACUUM"); }
    }

    /** Kopie pro cloud a zálohu, bez fotek z tohoto zařízení a bez nastavení. */
    synchronized void snapshot(File f) {
        f.delete();
        Sql o = open(f);
        try {
            o.begin();
            boolean ok = false;
            try {
                for (Object[] d : c.query("SELECT d FROM days")) for (Object[] r : c.query("SELECT d,data,sum,upd FROM days WHERE d=?", d[0])) o.exec(PUT, r);
                for (Object[] r : c.query("SELECT key,la,lo,name,addr,upd FROM places")) o.exec("REPLACE INTO places VALUES(?,?,?,?,?,?)", r);
                for (Object[] r : c.query("SELECT id,src,w,la,lo,name,ref,video,upd FROM photos WHERE src NOT IN ('local','phone')")) o.exec(PHOTO, r);
                ok = true;
            } finally { o.end(ok); }
        } finally { o.close(); }
    }

    static boolean isDb(File f) {
        byte[] b = new byte[15];
        try (FileInputStream in = new FileInputStream(f)) { return in.read(b) == 15 && new String(b, "ISO-8859-1").equals("SQLite format 3"); } catch (IOException e) { return false; }
    }

    /** Sloučí jinou databázi Časové osy. Vrací počet změněných dnů. */
    int mergeFile(File f) throws IOException {
        if (!isDb(f)) throw new Geo.FormatError("Soubor není databáze Časové osy.");
        final int[] n = {0};
        addrs = 0;
        Sql x = null;
        try {
            x = opener.open(f);
            final Sql o = x;
            tx(new Tx() { public void run() throws IOException {
                for (Object[] id : o.query("SELECT d FROM days")) {
                    Object[] r = o.query("SELECT data,upd FROM days WHERE d=?", id[0]).get(0);
                    int d = ((Long) id[0]).intValue();
                    Geo.Day neu = Geo.Day.of(Json.parse((String) r[0]));
                    double upd = Json.num(r[1]);
                    List<Object[]> have = c.query("SELECT data,upd FROM days WHERE d=?", id[0]);
                    if (have.isEmpty()) { put(c, d, neu, upd); n[0]++; continue; }
                    if (r[0].equals(have.get(0)[0])) continue;
                    Geo.Day old = Geo.Day.of(Json.parse((String) have.get(0)[0]));
                    if (Json.same(old.json(), neu.json())) continue;
                    boolean guess = neu.pts.isEmpty();
                    for (Map<String, Object> g : neu.segs) guess &= Geo.g(g) == 2;
                    if (guess) continue;
                    double u0 = Json.num(have.get(0)[1]);
                    Geo.Day m = upd >= u0 ? Geo.merge(old, neu) : Geo.merge(neu, old);
                    if (!Json.same(m.json(), old.json())) { put(c, d, m, Math.max(upd, u0)); n[0]++; }
                }
                for (Object[] r : o.query("SELECT key,la,lo,name,addr,upd FROM places")) {
                    List<Object[]> q = c.query("SELECT key,la,lo,name,addr,upd FROM places WHERE key=?", r[0]);
                    Object[] h = q.isEmpty() ? null : q.get(0), w = h == null || Json.num(r[5]) > Json.num(h[5]) ? r : h, l = w == r ? h : r;
                    String had = h == null ? "" : Json.str(h[4]), ad = Json.str(w[4]).isEmpty() && l != null ? Json.str(l[4]) : Json.str(w[4]);
                    if (!ad.isEmpty() && had.isEmpty()) addrs++;
                    if (w == r || !ad.equals(had)) c.exec("REPLACE INTO places VALUES(?,?,?,?,?,?)", w[0], w[1], w[2], w[3], ad, w[5]);
                }
                // u každého cloudu platí novější procházení fotek
                pics = 0;
                for (Object[] r : o.query("SELECT src,MAX(upd) FROM photos WHERE src NOT IN ('local','phone','demo') GROUP BY src")) {
                    List<Object[]> h = c.query("SELECT MAX(upd) FROM photos WHERE src=?", r[0]);
                    if (Json.num(r[1]) <= Json.num(h.get(0)[0])) continue;
                    c.exec("DELETE FROM photos WHERE src=?", r[0]);
                    for (Object[] x : o.query("SELECT id,src,w,la,lo,name,ref,video,upd FROM photos WHERE src=?", r[0])) c.exec(PHOTO, x);
                    pics++;
                }
                photoDays();
            } });
        } catch (RuntimeException e) {
            throw new Geo.FormatError("Databázi se nepodařilo přečíst.");
        } finally { if (x != null) x.close(); }
        return n[0];
    }
}
