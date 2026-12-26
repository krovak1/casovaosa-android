package cz.marek.casovaosa;

import cz.marek.casovaosa.Net.CloudError;
import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Timer;
import java.util.TimerTask;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicBoolean;

/** Vše, co umí aplikace mimo okno. Volání mají stejná jména jako v programu pro počítač, okno je společné. */
final class Core {
    /** Soubor vybraný uživatelem. */
    interface Src { String name(); long size(); InputStream open() throws IOException; }

    /** Co umí jen telefon. Metody pick* čekají na odpověď uživatele, null = zrušeno. */
    interface Host extends Cloud.Opener {
        List<Src> pickFiles();
        OutputStream pickSave(String name, String mime) throws IOException;
        List<Photos.Pic> phonePhotos(Map<String, Object> job, AtomicBoolean cancel) throws IOException;
        byte[] phoneThumb(Map<String, Object> ref, boolean big) throws IOException;
        void openPhoto(Map<String, Object> ref);
        void openLocation();
        void theme(String name);
        /** Zmenší obrázek na délku strany size; null, když ho telefon neumí. */
        byte[] shrink(byte[] image, int size);
        /** Během dlouhé práce nesmí zhasnout displej, na pozadí by Android odřízl internet. */
        void busy(boolean on);
        /** Zapne nebo vypne sledování polohy; při zapnutí se postupně zeptá na povolení. */
        void follow(boolean on) throws IOException;
        /** Stav sledování a povolení pro okno. */
        Map<String, Object> followState();
    }

    /** Hotový text JSON, který se už znovu nepřevádí. */
    static final class Raw { final String s; Raw(String s) { this.s = s; } }

    private interface Work { String run(Map<String, Object> job) throws IOException; }

    final Conf conf;
    final Store db;
    final Map<String, Cloud> svc = new LinkedHashMap<>();
    private final Host host;
    private final File dir, cache, thumbs;
    private final String version;
    volatile Map<String, Object> job = Json.obj("id", 0L, "on", false);
    private final AtomicBoolean cancel = new AtomicBoolean();
    private final Timer timer = new Timer(true);
    private TimerTask pending;
    final Names names;
    final Track track;

    Core(Host host, Sql.Opener sql, File dir, File cache, String version) {
        this.host = host; this.dir = dir; this.cache = cache; this.version = version;
        dir.mkdirs();
        thumbs = new File(cache, "nahledy");
        thumbs.mkdirs();
        conf = new Conf(dir);
        db = new Store(sql, new File(dir, Conf.CLOUD_FILE));
        for (Cloud c : new Cloud[]{new Cloud.OneDrive(dir), new Cloud.PCloud(dir), new Cloud.Dav(dir)}) svc.put(c.id, c);
        track = new Track(db);
        names = new Names(db, conf, new Runnable() { public void run() { autosync(4); } });
    }

    // ---------------------------------------------------------------- úlohy na pozadí
    private synchronized Object start(final String kind, boolean quiet, final Work w) throws CloudError {
        if (Json.yes(job.get("on"))) { if (quiet) return null; throw new CloudError("Ještě běží předchozí úloha."); }
        cancel.set(false);
        final Map<String, Object> j = new ConcurrentHashMap<>();
        j.putAll(Json.obj("id", Json.lng(job.get("id")) + 1, "on", true, "kind", kind, "quiet", quiet, "f", 0.0));
        job = j;
        Thread t = new Thread("uloha-" + kind) { @Override public void run() {
            host.busy(true);
            try { String m = w.run(j); j.put("msg", m == null ? "" : m); j.put("ok", true); }
            catch (IOException e) { j.put("error", e.getMessage() == null ? "Úlohu se nepodařilo dokončit." : e.getMessage()); }
            catch (OutOfMemoryError e) { j.put("error", "Na tak velký soubor nestačí paměť telefonu."); }
            catch (RuntimeException e) { e.printStackTrace(); j.put("error", "Neočekávaná chyba: " + e); }
            j.put("on", false);
            host.busy(false);
            if (j.containsKey("ok") && (kind.equals("import") || kind.equals("scan"))) autosync(4);
        } };
        t.start();
        return Json.obj("job", j.get("id"));
    }

    /** Po změně a po spuštění se databáze sama synchronizuje s vybraným cloudem. */
    synchronized void autosync(int delay) {
        final String sid = Json.str(conf.load().get("autosync"));
        Cloud c = svc.get(sid);
        if (c == null || !c.logged() || Json.yes(db.get("demo"))) return;
        if (pending != null) pending.cancel();
        timer.schedule(pending = new TimerTask() { @Override public void run() {
            try { if (start("sync", true, new Work() { public String run(Map<String, Object> j) throws IOException { return sync(sid); } }) == null) autosync(15); } catch (CloudError ignored) { }
        } }, delay * 1000L);
    }

    private void noDemo() throws IOException { if (Json.yes(db.get("demo"))) db.wipe(); }

    private String importFiles(List<Src> files, final Map<String, Object> j) throws IOException {
        noDemo();
        int n = 0;
        final int all = files.size();
        List<String> bad = new ArrayList<>();
        for (int i = 0; i < all; i++) {
            Src f = files.get(i);
            j.put("name", f.name());
            final int at = i;
            File tmp = new File(cache, "import.tmp");
            try {
                byte[] h = new byte[15];
                try (InputStream in = f.open()) { int k = 0, x; while (k < 15 && (x = in.read(h, k, 15 - k)) > 0) k += x; }
                if (new String(h, StandardCharsets.ISO_8859_1).equals("SQLite format 3")) {
                    try (InputStream in = f.open(); OutputStream o = new FileOutputStream(tmp)) { Net.copy(in, o, Long.MAX_VALUE); }
                    n += db.mergeFile(tmp);
                    db.touch();
                } else {
                    java.util.TreeMap<Integer, Geo.Day> days;
                    try (InputStream in = f.open()) { days = Geo.parse(in, f.size(), new Geo.Progress() { public void at(double x) { j.put("f", (at + .6 * Math.min(1, x)) / all); } }); }
                    n += db.addDays(days, new Geo.Progress() { public void at(double x) { j.put("f", (at + .6 + .4 * x) / all); } });
                }
            } catch (Geo.FormatError e) { bad.add(f.name() + ": " + e.getMessage());
            } catch (IOException | SecurityException e) { bad.add(f.name() + ": soubor nejde otevřít");
            } finally { tmp.delete(); }
        }
        if (!bad.isEmpty() && bad.size() == all) throw new Geo.FormatError(bad.get(0));
        return (n > 0 ? "Načteno, nových nebo změněných dnů: " + n + "." : "Všechno už v databázi bylo.") + (bad.isEmpty() ? "" : " Přeskočeno souborů: " + bad.size() + " (" + bad.get(0) + ")");
    }

    Object importNow(final List<Src> files) throws CloudError {
        return start("import", false, new Work() { public String run(Map<String, Object> j) throws IOException { return importFiles(files, j); } });
    }

    private String scan(final String src, String path, final Map<String, Object> j) throws IOException {
        conf.sub("folders", src, src.equals("phone") ? "všechny v telefonu" : path);      // hned, aby šlo přerušené procházení dokončit přes Aktualizovat
        Photos.Found f = src.equals("phone") ? Photos.finish(host.phonePhotos(j, cancel)) : Photos.scanCloud(svc.get(src), path, j, cancel, cache, new Photos.Early() {
            // fotky se ukážou hned, čas a poloha ze souborů se doplní potom
            public void show(List<Photos.Pic> l) throws IOException { if (l.isEmpty() || db.counts().get(src) != null) return; noDemo(); db.setPhotos(src, l); j.put("part", 1L); }
        });
        noDemo();
        db.setPhotos(src, f.items);
        int g = 0;
        for (Photos.Pic p : f.items) if (p.la != null) g++;
        return "Fotek a videí: " + f.items.size() + ", z toho s polohou: " + g + "." + (f.skipped > 0 ? " Přeskočeno bez data nebo snímků obrazovky: " + f.skipped + "." : "") + (Json.lng(j.get("bad")) > 0 ? " Nepodařilo se přečíst: " + j.get("bad") + ", zkuste Aktualizovat." : "");
    }

    /** Stáhne databázi z cloudu, pokud ji mezitím změnilo jiné zařízení, sloučí ji a vlastní změny nahraje zpátky. */
    String sync(String sid) throws IOException {
        noDemo();
        Cloud s = svc.get(sid);
        String folder = conf.dir(sid), path = Cloud.join(folder, Conf.CLOUD_FILE), rev = s.stat(path);
        if (rev == null && db.empty()) throw new CloudError("V této složce databáze není a v aplikaci zatím nejsou žádná data. Vyberte složku, kam ji uložil počítač.");
        File tmp = new File(cache, "sync.tmp");
        int n = 0;
        db.pics = db.addrs = 0;
        try {
            boolean need = rev == null || Json.num(db.get("dirty")) > Json.num(db.get("synced-" + sid));
            if (rev != null && !rev.equals(db.get("rev-" + sid))) {
                s.download(path, tmp);
                n = db.mergeFile(tmp);
                if (n > 0 || db.pics > 0) db.touch();
                if (db.addrs > 0) names.defer();
            }
            double t = Store.now();
            if (need) { db.snapshot(tmp); rev = s.upload(folder, Conf.CLOUD_FILE, tmp); }
            db.set("synced-" + sid, t);
            db.set("rev-" + sid, rev);
            db.set("last-" + sid, Store.now());
        } finally { tmp.delete(); new File(cache, "sync.tmp-journal").delete(); }
        return "Databáze je synchronizovaná, cloud: " + s.title + "." + (n > 0 ? " Z cloudu přibylo nebo se změnilo dnů: " + n + "." : "") + (db.pics > 0 ? " Seznam fotek je aktualizovaný." : "") + (db.addrs > 0 ? " Názvů míst přibylo: " + db.addrs + "." : "");
    }

    // ---------------------------------------------------------------- fotky
    byte[] image(String id, boolean big) throws IOException {
        Object[] p = db.photo(id);
        if (p == null) return null;
        String src = (String) p[0];
        Map<String, Object> ref = Json.map(Json.parse((String) p[2]));
        if (src.equals("demo")) return Demo.picture(id).getBytes(StandardCharsets.UTF_8);
        File f;
        try { f = new File(thumbs, Cloud.b64(MessageDigest.getInstance("SHA-256").digest((id + "|" + ref.get("hash") + "|" + big).getBytes(StandardCharsets.UTF_8)))); } catch (java.security.NoSuchAlgorithmException e) { throw new IOException(e); }
        if (f.exists()) { f.setLastModified(System.currentTimeMillis()); try (InputStream in = new java.io.FileInputStream(f)) { return Net.all(in, 40_000_000); } }
        byte[] b = null;
        if (src.equals("phone")) b = host.phoneThumb(ref, big);
        else if (svc.containsKey(src)) {
            Cloud s = svc.get(src);
            if (!s.logged()) throw new CloudError("Tahle fotka je uložená v cloudu " + s.title + ", který tu není připojený. Připojte ho v části Cloud.", 401);
            try { b = s.thumb(ref, big); } catch (CloudError e) {
                if (e.code == 401 || Json.lng(p[3]) != 0) throw e;
                b = host.shrink(s.original(ref), big ? 1600 : 400);          // cloud náhled nemá: zmenšit originál
                if (b == null) throw new CloudError("Formát téhle fotky neumí aplikace zobrazit.", 404);
            }
        }
        if (b != null) {
            File t = new File(thumbs, "t" + Cloud.rnd(6));
            try (OutputStream o = new FileOutputStream(t)) { o.write(b); }
            t.renameTo(f);
        }
        return b;
    }

    /** Náhledy nejvýš 300 MB, nejdéle nepoužité zmizí. */
    void trim() {
        File[] l = thumbs.listFiles();
        if (l == null) return;
        long sum = 0;
        final Map<File, Long> at = new HashMap<>();
        for (File f : l) { sum += f.length(); at.put(f, f.lastModified()); }
        java.util.Arrays.sort(l, new java.util.Comparator<File>() { public int compare(File a, File b) { return Long.compare(at.get(a), at.get(b)); } });
        for (int i = 0; i < l.length && sum > 300_000_000; i++) { sum -= l[i].length(); l[i].delete(); }
    }

    // ---------------------------------------------------------------- volání z okna
    /** Vrací text JSON {ok: …} nebo {error: …}. */
    String call(String name, String args) {
        try {
            Object r = run(name, Json.map(Json.parse(args)));
            return r instanceof Raw ? "{\"ok\":" + ((Raw) r).s + "}" : Json.write(Json.obj("ok", r));
        } catch (IOException e) { return Json.write(Json.obj("error", e.getMessage() == null ? "Nepodařilo se." : e.getMessage(), "code", e instanceof CloudError ? (long) ((CloudError) e).code : 0L));
        } catch (RuntimeException e) { e.printStackTrace(); return Json.write(Json.obj("error", "Neočekávaná chyba: " + e)); }
    }

    private static String s(Map<String, Object> a, String k) { return Json.str(a.get(k)); }

    private Cloud cloud(Map<String, Object> a) throws CloudError { Cloud c = svc.get(s(a, "src")); if (c == null) throw new CloudError("Neznámý cloud."); return c; }

    private static String trim(String p) { return p.replaceAll("^/+|/+$", ""); }

    private Object run(String name, final Map<String, Object> a) throws IOException {
        switch (name) {
            case "state": {
                Map<String, Object> m = conf.load(), c = Json.obj();
                for (Cloud x : svc.values()) c.put(x.id, Json.obj("title", x.title, "on", x.logged(), "user", x.a("user"), "last", db.get("last-" + x.id), "photos", x.hasPhotos, "dir", conf.dir(x.id)));
                m.put("version", version);
                m.put("demo", Json.yes(db.get("demo")));
                m.put("counts", db.counts());
                m.put("cloud", c);
                m.put("follow", host.followState());
                m.put("local", Json.obj("key", "phone", "title", "Tento telefon", "sub", "fotky uložené v telefonu"));
                return m;
            }
            case "photoerror":
                try { return image(s(a, "id"), Json.yes(a.get("big"))) != null ? "" : "Náhled není k dispozici."; } catch (IOException e) { return Json.str(e.getMessage()); }
            case "job": return new HashMap<>(job);
            case "cancel": cancel.set(true); return null;
            case "days":
                if (Json.yes(conf.load().get("follow"))) { track.flush(); track.build(System.currentTimeMillis() / 1000); }
                return new Raw(db.overview());
            case "day": {
                int d = (int) Json.num(a.get("d"));
                Geo.Day r = db.day(d);
                if (r == null) r = new Geo.Day();
                return Json.obj("segs", r.segs, "track", Geo.track(d, r));
            }
            case "year": {
                StringBuilder b = new StringBuilder("[");           // po dnech rovnou do textu, celý rok by zabral moc paměti
                for (Object[] r : db.between(Json.lng(a.get("from")), Json.lng(a.get("to")))) {
                    int d = ((Long) r[0]).intValue();
                    List<Object> l = new ArrayList<>();
                    for (Object o : Geo.track(d, Geo.Day.of(Json.parse((String) r[1])))) {
                        Map<String, Object> t = Json.map(o);
                        if (!"a".equals(t.get("k"))) continue;
                        List<Object> x = Geo.thin(Json.list(t.get("pts")));
                        x.add(0, t.get("m"));
                        l.add(x);
                    }
                    b.append(b.length() > 1 ? "," : "").append('[').append(d).append(',');
                    Json.write(l, b);
                    b.append(']');
                }
                return new Raw(b.append(']').toString());
            }
            case "follow":
                host.follow(Json.yes(a.get("on")));
                if (Json.yes(a.get("on")) && s(conf.load(), "autosync").isEmpty())
                    for (Cloud c : svc.values()) if (c.logged() && db.get("last-" + c.id) != null) { conf.set("autosync", c.id); break; }      // zapsané dny se mají do cloudu ukládat samy
                return host.followState();
            case "fix": {
                Map<String, Object> f = Json.obj("k", s(a, "k").equals("a") ? "a" : "v", "s", Json.lng(a.get("s")), "e", Json.lng(a.get("e")), "w", Geo.round(Store.now(), 3));
                for (String k : new String[]{"m", "nm", "pid", "la", "lo", "sub", "x", "n"}) if (a.get(k) != null && !"".equals(a.get(k)) && !Boolean.FALSE.equals(a.get(k))) f.put(k, a.get(k));
                db.fix(f);
                track.forget();
                autosync(20);
                return null;
            }
            case "now": return Json.yes(conf.load().get("follow")) && !Json.yes(db.get("demo")) ? track.here() : null;
            case "near": return near(Json.num(a.get("la")), Json.num(a.get("lo")));
            case "wiki": return wiki(a);
            case "name": db.name(s(a, "key"), Json.num(a.get("la")), Json.num(a.get("lo")), (String) a.get("name"), null); autosync(20); return null;
            case "address": return Json.obj("addr", names.ask(s(a, "key"), Json.num(a.get("la")), Json.num(a.get("lo"))));
            case "addrq": names.queue(a.get("first"), a.get("all")); return null;
            case "addrs": return names.state((int) Json.num(a.get("n")));
            case "import": { List<Src> f = host.pickFiles(); return f == null || f.isEmpty() ? null : importNow(f); }
            case "demo": if (!db.empty()) throw new CloudError("Ukázka jde zapnout jen v prázdné aplikaci."); Demo.fill(db); return null;
            case "wipe": {
                conf.set("autosync", "");
                names.queue(new ArrayList<Object>(), new ArrayList<Object>());
                conf.set("folders", Json.obj());
                db.wipe();
                track.reset();
                File[] l = thumbs.listFiles();
                if (l != null) for (File f : l) f.delete();
                return null;
            }
            case "login": {
                final Cloud c = cloud(a);
                final boolean app = Json.yes(a.get("app"));
                return start(c instanceof Cloud.Dav ? "dav" : "login", false, new Work() { public String run(Map<String, Object> j) throws IOException {
                    if (c instanceof Cloud.Dav) ((Cloud.Dav) c).login(s(a, "url"), s(a, "user"), s(a, "password"));
                    else if (c instanceof Cloud.OneDrive) ((Cloud.OneDrive) c).login(app, host, cancel);
                    else ((Cloud.PCloud) c).login(app, host, cancel);
                    if (s(conf.load(), "autosync").isEmpty()) { conf.set("autosync", c.id); autosync(5); }      // první připojený cloud je výchozí, dokud si uživatel nevybere jiný
                    return c.title + " je připojený. Teď vyberte složku s databází.";
                } });
            }
            case "logout": cloud(a).logout(); if (s(a, "src").equals(conf.load().get("autosync"))) conf.set("autosync", ""); return null;
            case "folders": {
                String p = trim(s(a, "path"));
                Cloud c = cloud(a);
                return Json.obj("dirs", c.folders(p), "db", Json.yes(a.get("db")) && c.stat(Cloud.join(p, Conf.CLOUD_FILE)) != null);
            }
            case "mkdir": {
                String n = s(a, "name").trim().replaceAll("^\\.+|\\.+$", "");
                if (n.isEmpty() || n.matches(".*[\"*:<>?/\\\\|].*")) throw new CloudError("Název složky je prázdný nebo obsahuje nepovolené znaky.");
                String p = Cloud.join(trim(s(a, "path")), n);
                cloud(a).mkdir(p);
                return p;
            }
            case "scan": {
                final String src = s(a, "src");
                if (!src.equals("phone")) cloud(a);
                return start("scan", false, new Work() { public String run(Map<String, Object> j) throws IOException { return scan(src, trim(s(a, "path")), j); } });
            }
            case "unscan": db.setPhotos(s(a, "src"), new ArrayList<Photos.Pic>()); conf.sub("folders", s(a, "src"), null); return null;
            case "sync": { final String sid = cloud(a).id; return start("sync", false, new Work() { public String run(Map<String, Object> j) throws IOException { return sync(sid); } }); }
            case "set":
                if (a.get("theme") != null) { conf.set("theme", s(a, "theme")); host.theme(s(a, "theme")); }
                if (a.get("autosync") != null) { conf.set("autosync", s(a, "autosync")); autosync(2); }
                if (a.get("names") != null) conf.set("names", Json.yes(a.get("names")));
                if (a.get("hint") != null) conf.set("hint", Json.yes(a.get("hint")));
                if (a.get("wiki") != null) conf.set("wiki", Json.yes(a.get("wiki")));
                return null;
            case "dbdir":
                conf.sub("dirs", cloud(a).id, trim(s(a, "path")));
                for (String k : new String[]{"rev-", "synced-", "last-"}) db.set(k + s(a, "src"), null);
                return null;
            case "open": {
                if (a.get("photo") != null) {
                    Object[] p = db.photo(s(a, "photo"));
                    if (p == null) return null;
                    Map<String, Object> ref = Json.map(Json.parse((String) p[2]));
                    if (p[0].equals("phone")) host.openPhoto(ref); else if (p[0].equals("pc")) host.open("https://my.pcloud.com/"); else if (s(ref, "web").startsWith("https://")) host.open(s(ref, "web"));
                } else if (s(a, "to").equals("osm")) host.open("https://www.openstreetmap.org/copyright");
                else if (s(a, "to").equals("wiki")) host.open("https://cs.wikipedia.org/?curid=" + Json.lng(a.get("id")));
                else if (s(a, "to").equals("location")) host.openLocation();
                return null;
            }
            case "export": return export(a);
            default: throw new CloudError("Neznámé volání " + name);
        }
    }

    static String[] OVERPASS = {"https://overpass-api.de/api/interpreter", "https://overpass.private.coffee/api/interpreter"};       // druhý, když je první přetížený
    private static final String[] KINDS = {"shop", "amenity", "leisure", "tourism", "office", "craft", "healthcare", "historic", "railway"};
    private static final java.util.List<String> DULL = java.util.Arrays.asList("parking", "bench", "recycling", "parking_entrance", "bicycle_parking", "vending_machine", "waste_basket", "atm", "charging_station", "memorial");

    /** Podniky a místa v okolí z OpenStreetMap, když se uživatel rozhoduje, kde byl. */
    private Object near(double la, double lo) throws IOException {
        String q = String.format(java.util.Locale.ROOT, "[out:json][timeout:15];nwr(around:100,%.5f,%.5f)[\"name\"][~\"^(shop|amenity|leisure|tourism|office|craft|healthcare|historic|railway)$\"~\".\"];out center tags 80;", la, lo);
        List<Object> out = new ArrayList<>();
        Map<String, Object> j = null;
        for (int i = 0; j == null; i++) try { j = Net.request(OVERPASS[i] + "?" + Net.form("data", q), "GET", null, null).json(); } catch (IOException e) { if (i == OVERPASS.length - 1) throw new CloudError("Podniky v okolí se teď nepodařilo zjistit."); }
        for (Object o : Json.list(j.get("elements"))) {
            Map<String, Object> e = Json.map(o), t = Json.map(e.get("tags")), c = e.get("lat") != null ? e : Json.map(e.get("center"));
            String kind = "";
            for (String k : KINDS) if (kind.isEmpty()) kind = s(t, k);
            if (c.get("lat") == null || DULL.contains(kind)) continue;
            out.add(Json.obj("pid", "osm:" + e.get("type") + "/" + e.get("id"), "nm", t.get("name"), "la", c.get("lat"), "lo", c.get("lon"), "t", kind, "km", Geo.round(Geo.dist(la, lo, Json.num(c.get("lat")), Json.num(c.get("lon"))), 4)));
        }
        java.util.Collections.sort(out, new java.util.Comparator<Object>() { public int compare(Object x, Object y) { return Double.compare(Json.num(Json.map(x).get("km")), Json.num(Json.map(y).get("km"))); } });
        return out.size() > 40 ? new ArrayList<>(out.subList(0, 40)) : out;
    }

    /** Uložení do cloudu z naplánované úlohy, když okno neběží. Čeká na dokončení. */
    void syncNow() {
        String sid = Json.str(conf.load().get("autosync"));
        Cloud c = svc.get(sid);
        if (c == null || !c.logged() || Json.yes(db.get("demo"))) return;
        track.flush();
        track.build(System.currentTimeMillis() / 1000);
        if (Json.num(db.get("dirty")) <= Json.num(db.get("synced-" + sid))) return;
        autosync(0);
        for (int i = 0; i < 600; i++) { Cloud.sleep(500); if (i > 4 && !Json.yes(job.get("on"))) return; }
    }

    /** Kolik otázek z posledních tří dnů čeká na odpověď. */
    int questions() {
        int n = 0;
        long d = Math.floorDiv(System.currentTimeMillis() / 1000 + Geo.localOff(System.currentTimeMillis() / 1000.0), (long) Geo.DAY);
        try {
            for (Object[] r : db.sums()) if (Json.lng(r[0]) > d - 3) {
                Map<String, Object> m = Json.map(Json.parse((String) r[1]));
                n += Json.list(m.get("q")).size();
                for (Object v : Json.list(m.get("v"))) if (Json.num(Json.map(v).get("q")) != 0) n++;
            }
        } catch (IOException ignored) { }
        return n;
    }

    static String WIKI = "https://cs.wikipedia.org/w/api.php";

    /** Zajímavost o okolí místa z české Wikipedie. Každé místo se zjišťuje jen jednou. */
    private Object wiki(Map<String, Object> a) throws IOException {
        if (!Json.yes(conf.load().get("wiki")) || Json.yes(db.get("demo"))) return null;
        String key = s(a, "key");
        Object h = db.get("wiki");
        Map<String, Object> have = h == null ? Json.obj() : Json.map(h);
        if (!have.containsKey(key)) {
            Map<String, Object> best = Json.obj(), j;
            try {
                j = Net.request(WIKI + "?" + Net.form("action", "query", "format", "json", "formatversion", "2", "generator", "geosearch", "ggsradius", "1500", "ggslimit", "6",
                    "ggscoord", String.format(java.util.Locale.ROOT, "%.3f|%.3f", Json.num(a.get("la")), Json.num(a.get("lo"))), "prop", "extracts", "exintro", "1", "explaintext", "1", "exchars", "320", "exlimit", "6"), "GET", null, null).json();
            } catch (IOException e) { return null; }
            for (Object o : Json.list(Json.map(j.get("query")).get("pages"))) { Map<String, Object> p = Json.map(o); if (s(p, "extract").length() > s(best, "extract").length()) best = p; }
            have.put(key, s(best, "extract").length() > 80 ? Json.obj("id", best.get("pageid"), "title", best.get("title"), "text", s(best, "extract").trim()) : null);
            db.set("wiki", have);
        }
        return have.get(key);
    }

    private Object export(Map<String, Object> a) throws IOException {
        if (a.get("d") != null) {
            int d = (int) Json.num(a.get("d"));
            Geo.Day r = db.day(d);
            if (r == null) throw new CloudError("Pro tento den není žádná trasa.");
            final Map<String, String> names = new HashMap<>();
            for (Object n : db.names()) names.put(Json.str(Json.map(n).get("key")), Json.str(Json.map(n).get("name")));
            String file = "casova-osa-" + Geo.iso(d) + ".gpx", x = Geo.toGpx(d, r, new Geo.Namer() { public String of(Map<String, Object> g) {
                String n = names.get(Json.str(g.get("pid")));
                return n != null && !n.isEmpty() ? n : g.get("nm") != null ? Json.str(g.get("nm")) : "Místo";
            } });
            try (OutputStream o = host.pickSave(file, "application/gpx+xml")) { if (o == null) return null; o.write(x.getBytes(StandardCharsets.UTF_8)); }
            return Json.obj("saved", file);
        }
        String file = "casovaosa-zaloha-" + java.time.LocalDate.now() + ".db";
        File tmp = new File(cache, "zaloha.tmp");
        try (OutputStream o = host.pickSave(file, "application/octet-stream")) {
            if (o == null) return null;
            db.snapshot(tmp);
            try (InputStream in = new java.io.FileInputStream(tmp)) { Net.copy(in, o, Long.MAX_VALUE); }
        } finally { tmp.delete(); }
        return Json.obj("saved", file);
    }
}
