package cz.marek.casovaosa;

import cz.marek.casovaosa.Net.CloudError;
import java.io.IOException;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * Názvy míst z OpenStreetMap (Nominatim), postupně na pozadí, dokud je okno vidět.
 * Pravidla služby: nejvýš 1 dotaz za sekundu, u dlouhých úloh nejvýš 4 za minutu, jedno vlákno, jedno zařízení,
 * výsledky ukládat a na nic se neptat dvakrát. Když názvy doplňuje počítač, telefon čeká.
 */
final class Names implements Runnable {
    static String URL = "https://nominatim.openstreetmap.org/reverse";
    static long FAST = 1100, SLOW = 15000;
    private static final int BATCH = 120;

    static final class Unknown extends CloudError { Unknown() { super("Pro tohle místo OpenStreetMap adresu nezná."); } }

    private static final class Item { final String key; final double la, lo; Item(String k, double a, double b) { key = k; la = a; lo = b; } }

    private final Store db;
    private final Conf conf;
    private final Runnable saved;
    private final Object net = new Object();
    private List<Item> first = new ArrayList<>(), rest = new ArrayList<>();
    private final List<Object> fresh = new ArrayList<>();
    private long last = -100000, until = -100000, other = -100000, seen;
    private String why = "";
    private Thread thread;

    Names(Store db, Conf conf, Runnable saved) { this.db = db; this.conf = conf; this.saved = saved; }

    private static long ms() { return System.nanoTime() / 1000000; }

    private boolean on() { return Json.yes(conf.load().get("names")) && !Json.yes(db.get("demo")); }

    /** Jeden dotaz. Volá se i ručně z detailu místa. */
    String ask(String key, double la, double lo) throws IOException {
        Map<String, Object> j;
        synchronized (net) {
            Cloud.sleep(Math.max(0, last + FAST - ms()));
            last = ms();
            String u = Json.str(conf.load().get("nominatim"));
            j = Net.request((u.isEmpty() ? URL : u) + "?" + Net.form("format", "jsonv2", "lat", "" + la, "lon", "" + lo, "zoom", "18", "accept-language", "cs"), "GET", null, null).json();
        }
        Map<String, Object> d = Json.map(j.get("address"));
        String road = first(d, "road", "suburb", "hamlet"), no = Json.str(d.get("house_number")), town = first(d, "city", "town", "village", "municipality"), nm = Json.str(j.get("name"));
        StringBuilder b = new StringBuilder();
        for (String x : new String[]{nm.equals(Json.str(d.get("road"))) ? "" : nm, (road + " " + no).trim(), town}) if (!x.isEmpty()) b.append(b.length() > 0 ? ", " : "").append(x);
        String r = b.length() > 0 ? b.toString() : Json.str(j.get("display_name"));
        if (r.isEmpty()) throw new Unknown();
        db.name(key, la, lo, null, r);
        return r;
    }

    private static String first(Map<String, Object> m, String... k) { for (String x : k) if (m.get(x) != null) return Json.str(m.get(x)); return ""; }

    private List<Item> items(Object l) {
        Set<String> skip = new HashSet<>();
        for (Object k : Json.list(db.get("noaddr"))) skip.add(Json.str(k));
        List<Item> r = new ArrayList<>();
        for (Object o : Json.list(l)) { List<Object> x = Json.list(o); if (x.size() == 3 && !skip.contains(Json.str(x.get(0)))) r.add(new Item(Json.str(x.get(0)), Json.num(x.get(1)), Json.num(x.get(2)))); }
        return r;
    }

    /** null = tuhle frontu neměnit. */
    void queue(Object f, Object r) {
        List<Item> a = f == null ? null : items(f), b = r == null ? null : items(r);
        synchronized (this) {
            if (a != null) first = a;
            if (b != null) rest = b;
            seen = ms();
            if (thread == null && !(first.isEmpty() && rest.isEmpty())) { thread = new Thread(this, "nazvy"); thread.setDaemon(true); thread.start(); }
            notifyAll();
        }
    }

    /** Názvy právě přišly z jiného zařízení, takže na nich pracuje ono. */
    synchronized void defer() { other = ms() + 3600000; }

    Object state(int n) {
        boolean on = on();
        synchronized (this) {
            seen = ms();
            Set<String> l = new HashSet<>();
            for (Item x : first) l.add(x.key);
            for (Item x : rest) l.add(x.key);
            return Json.obj("on", on, "left", (long) l.size(), "why", why.isEmpty() && ms() < other ? "Právě je doplňuje jiné zařízení, přijdou se synchronizací." : why, "n", (long) fresh.size(), "new", new ArrayList<>(fresh.subList(Math.min(n, fresh.size()), fresh.size())));
        }
    }

    private static void drop(List<Item> l, String key) { for (int i = l.size(); i-- > 0; ) if (l.get(i).key.equals(key)) l.remove(i); }

    @Override public void run() {
        int count = 0;
        while (true) {
            Item x = null;
            boolean on = on(), save = false;
            synchronized (this) {
                long wait = 5000;
                if (!on || first.isEmpty() && rest.isEmpty()) save = count > 0;
                else if (ms() - seen < 20000) {                       // okno se hlásí každé 4 s; na pozadí by Android odřízl internet
                    // otevřený den má přednost, i když hromadné doplňování přenechal počítači
                    wait = Math.max(until, first.isEmpty() ? Math.max(other, last + SLOW) : last + FAST) - ms();
                    if (wait <= 0) x = first.isEmpty() ? rest.get(0) : first.get(0);
                }
                if (x == null && !save) { try { wait(Math.max(1, Math.min(wait, 5000))); } catch (InterruptedException e) { return; } continue; }
            }
            if (save) { count = 0; saved.run(); continue; }
            String addr = "";
            try {
                addr = db.addr(x.key);
                if (addr.isEmpty()) { addr = ask(x.key, x.la, x.lo); count++; }
                synchronized (this) { why = ""; }
            } catch (Unknown e) {
                List<Object> no = new ArrayList<>(Json.list(db.get("noaddr")));
                no.add(x.key);
                db.set("noaddr", no);
            } catch (IOException | RuntimeException e) {          // bez internetu za minutu, při odmítnutí za hodinu
                boolean busy = e instanceof CloudError && ((CloudError) e).code != 0;
                synchronized (this) { until = ms() + (busy ? 3600000 : 60000); why = busy ? "OpenStreetMap teď dotazy nepřijímá, zkusím to za hodinu." : "Čekám na připojení k internetu."; }
                continue;
            }
            synchronized (this) {
                drop(first, x.key);
                drop(rest, x.key);
                if (!addr.isEmpty()) fresh.add(Json.arr(new Object[]{x.key, x.la, x.lo, addr}));
            }
            if (count >= BATCH) { count = 0; saved.run(); }
        }
    }
}
