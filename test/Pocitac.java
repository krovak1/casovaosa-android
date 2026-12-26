package cz.marek.casovaosa;

import com.sun.net.httpserver.*;
import java.io.*;
import java.net.*;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicBoolean;

/** Spustí jádro aplikace pro Android na počítači. „java … Pocitac <data> <web> [adresa napodobených cloudů]“ */
public final class Pocitac {
    static String mime(byte[] b) { return b != null && b.length > 0 && b[0] == (byte) 0x3c ? "image/svg+xml" : "image/jpeg"; }
    static List<Core.Src> files = new ArrayList<>();
    static File saved;
    static boolean on_;
    static Core core_;

    public static void main(String[] a) throws Exception {
        if (a.length > 2) { Cloud.OneDrive.GRAPH = "http://" + a[2] + "/graph"; Cloud.OneDrive.AUTH = "http://" + a[2] + "/ms"; Cloud.PCloud.SCHEME = "http"; Names.URL = "http://" + a[2] + "/nominatim"; Core.WIKI = "http://" + a[2] + "/wiki"; Core.OVERPASS = new String[]{"http://127.0.0.1:1/x", "http://" + a[2] + "/overpass"}; Names.FAST = 20; Names.SLOW = a.length > 3 ? 300 : 60; }
        final File dir = new File(a[0]);
        final Core core = new Core(new Core.Host() {
            public List<Core.Src> pickFiles() { return files; }
            public OutputStream pickSave(String n, String m) throws IOException { return new FileOutputStream(saved = new File(dir, n)); }
            public List<Photos.Pic> phonePhotos(Map<String, Object> j, AtomicBoolean c) { return new ArrayList<>(); }
            public byte[] phoneThumb(Map<String, Object> r, boolean b) { return null; }
            public void openPhoto(Map<String, Object> r) { }
            public void openLocation() { }
            public void theme(String n) { }
            public byte[] shrink(byte[] b, int s) { return new byte[]{(byte) 255, (byte) 216, (byte) 255, 'm'}; }
            public void busy(boolean on) { }
            public void follow(boolean on) { on_ = on; try { core_.conf.set("follow", on); } catch (Exception e) { throw new RuntimeException(e); } }
            public Map<String, Object> followState() { return Json.obj("on", on_, "run", on_, "fine", on_, "always", on_, "battery", false, "gps", true); }
            public void waitBack(AtomicBoolean c) { }
            public String webLogin(String u) { try { HttpURLConnection c = (HttpURLConnection) new URL(u).openConnection(); c.setInstanceFollowRedirects(false); return c.getHeaderField("Location"); } catch (IOException e) { return null; } }
            public void open(String u) { System.err.println("OPEN " + u); }
        }, Jdbc.OPEN, new File(dir, "data"), new File(dir, "cache"), "test");
        core_ = core;
        final Path web = Paths.get(a[1]);
        HttpServer s = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        s.setExecutor(Executors.newCachedThreadPool());
        s.createContext("/", new HttpHandler() { public void handle(HttpExchange x) throws IOException {
            String p = x.getRequestURI().getPath();
            byte[] b = null;
            String t = "application/octet-stream";
            try {
                byte[] in = Net.all(x.getRequestBody(), 100_000_000);
                if (p.equals("/test/files")) { files.clear(); for (final String f : new String(in, "UTF-8").split("\n")) files.add(new Core.Src() {
                    public String name() { return new File(f).getName(); } public long size() { return new File(f).length(); } public InputStream open() throws IOException { return new FileInputStream(f); } }); b = in; }
                else if (p.equals("/test/walk")) b = Json.write(Chodec.go(core.track, Json.map(Json.parse(new String(in, "UTF-8"))))).getBytes("UTF-8");
                else if (p.startsWith("/test/acc/")) { core.svc.get(p.substring(10)).save(Json.map(Json.parse(new String(in, "UTF-8")))); if (p.endsWith("od")) { Cloud.OneDrive o = (Cloud.OneDrive) core.svc.get("od"); o.access = "tok"; o.until = Long.MAX_VALUE; } b = in; }
                else if (p.startsWith("/api/")) { b = core.call(p.substring(5), new String(in, "UTF-8")).getBytes("UTF-8"); t = "application/json"; }
                else if (p.equals("/photo")) { Map<String, String> q = new HashMap<>(); for (String kv : x.getRequestURI().getRawQuery().split("&")) q.put(kv.split("=")[0], URLDecoder.decode(kv.substring(kv.indexOf('=') + 1), "UTF-8")); b = core.image(q.get("id"), "l".equals(q.get("s"))); t = mime(b); }
                else { Path f = web.resolve(p.equals("/") ? "index.html" : p.substring(1)); if (Files.exists(f)) { b = Files.readAllBytes(f); t = p.endsWith(".js") ? "text/javascript" : p.endsWith(".css") ? "text/css" : p.endsWith(".svg") ? "image/svg+xml" : "text/html; charset=utf-8"; } }
            } catch (Throwable e) { e.printStackTrace(); }
            x.getResponseHeaders().set("Content-Type", t);
            x.sendResponseHeaders(b == null ? 404 : 200, b == null ? -1 : b.length);
            if (b != null) x.getResponseBody().write(b);
            x.close();
        } });
        s.start();
        System.out.println(s.getAddress().getPort());
        System.out.flush();
    }
}
