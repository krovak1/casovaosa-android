package cz.marek.casovaosa;

import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.Map;

/** Nastavení a účty v soukromé složce aplikace, kam se jiné aplikace nedostanou. */
final class Conf {
    static final String CLOUD_DIR = "Moje Dokumenty/Databaze/casovaosa", CLOUD_FILE = "casovaosa.db";
    private final File f;

    Conf(File dir) { f = new File(dir, "nastaveni.json"); }

    static String read(File f) throws IOException { try (FileInputStream in = new FileInputStream(f)) { return new String(Net.all(in, 100_000_000), StandardCharsets.UTF_8); } }

    static void write(File f, String s) throws IOException {
        File t = new File(f.getPath() + ".tmp");
        try (FileOutputStream o = new FileOutputStream(t)) { o.write(s.getBytes(StandardCharsets.UTF_8)); o.getFD().sync(); }
        if (!t.renameTo(f)) throw new IOException("Nastavení se nepodařilo uložit.");
    }

    synchronized Map<String, Object> load() {
        Map<String, Object> m = Json.obj("theme", "dark", "dirs", Json.obj(), "autosync", "", "folders", Json.obj(), "names", true, "wiki", true, "follow", false);
        try { m.putAll(Json.map(Json.parse(read(f)))); } catch (IOException ignored) { }
        return m;
    }

    synchronized void set(String k, Object v) throws IOException { Map<String, Object> m = load(); m.put(k, v); write(f, Json.write(m)); }

    /** Složka databáze v daném cloudu; dokud si ji uživatel nevybere, platí stejná výchozí jako na počítači. */
    String dir(String src) { Object d = Json.map(load().get("dirs")).get(src); return d == null ? CLOUD_DIR : d.toString(); }

    synchronized void sub(String k, String src, Object v) throws IOException { Map<String, Object> m = Json.map(load().get(k)); if (v == null) m.remove(src); else m.put(src, v); set(k, m); }
}
