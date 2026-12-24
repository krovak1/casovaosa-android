package cz.marek.casovaosa;

import cz.marek.casovaosa.Net.Body;
import cz.marek.casovaosa.Net.CloudError;
import cz.marek.casovaosa.Net.Res;
import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.net.URL;
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Base64;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicBoolean;
import javax.xml.parsers.SAXParserFactory;
import org.xml.sax.Attributes;
import org.xml.sax.SAXException;
import org.xml.sax.helpers.DefaultHandler;

/** OneDrive, pCloud a vlastní server WebDAV. Registrace aplikací patří Marku Chromému a jsou bez tajného klíče. */
abstract class Cloud {
    interface Opener {
        void open(String url);
        /** Počká, až se uživatel vrátí z prohlížeče. Aplikaci na pozadí totiž Android může odříznout od internetu. */
        void waitBack(AtomicBoolean cancel);
        /** Přihlášení ve vlastním okně aplikace. Vrací adresu localhost, na kterou se stránka vrátila, null = zavřeno. */
        String webLogin(String url);
    }
    interface Tick { void hit(); }

    static final String JS = "application/json";
    final String id, title;
    final boolean hasPhotos;
    private final File file;
    Map<String, Object> acc = new HashMap<>();

    Cloud(String id, String title, boolean hasPhotos, File dir) {
        this.id = id; this.title = title; this.hasPhotos = hasPhotos;
        file = new File(dir, "ucet-" + id + ".json");
        try { acc = Json.map(Json.parse(Conf.read(file))); } catch (IOException ignored) { }
    }

    final boolean logged() { return !acc.isEmpty(); }
    final void save(Map<String, Object> a) throws IOException { acc = a; Conf.write(file, Json.write(a)); }
    final void logout() { acc = new HashMap<>(); file.delete(); }
    final String a(String k) { return Json.str(acc.get(k)); }

    abstract List<String> folders(String path) throws IOException;
    abstract void mkdir(String path) throws IOException;
    abstract String stat(String path) throws IOException;
    abstract void download(String path, File into) throws IOException;
    abstract void put(String folder, String name, File f) throws IOException;

    final String upload(String folder, String name, File f) throws IOException { mkdir(folder); put(folder, name, f); return stat(join(folder, name)); }

    List<Photos.Pic> photos(String path, Tick t, AtomicBoolean cancel) throws IOException { throw new CloudError("Odsud fotky načíst nejde."); }
    /** Adresa celého souboru, platí zhruba hodinu. */
    String fileUrl(Map<String, Object> ref) throws IOException { throw new CloudError("Soubor nejde stáhnout.", 404); }

    static int secs(String retry, int n) { return Math.min(20, retry != null && retry.matches("\\d{1,4}") ? Integer.parseInt(retry) : 1 << n); }

    /** Prvních n bajtů fotky. Adresa ze seznamu mohla mezitím vypršet, pak se vyžádá nová. */
    final byte[] head(Photos.Pic p, int n) throws IOException {
        for (int k = 0; ; k++) try { return Net.first(k == 0 && p.url != null ? p.url : fileUrl(p.ref), n); } catch (CloudError e) {
            if (k == 3 || e.code == 401 && p.url == null) throw e;
            if (e.code == 0 || e.code == 429 || e.code >= 500) sleep(1000L * secs(e.retry, k));
        }
    }

    final byte[] original(Map<String, Object> ref) throws IOException { return Net.request(fileUrl(ref), "GET", null, null).body; }
    byte[] thumb(Map<String, Object> ref, boolean big) throws IOException { throw new CloudError("Náhled není k dispozici.", 404); }

    static String join(String a, String b) { return a.isEmpty() ? b : a + "/" + b; }
    static List<String> parts(String p) { List<String> l = new ArrayList<>(); for (String x : p.split("/")) if (!x.isEmpty()) l.add(x); return l; }
    static List<String> sorted(List<String> l) { Collections.sort(l, String.CASE_INSENSITIVE_ORDER); return l; }
    static void stop(AtomicBoolean c) throws CloudError { if (c.get()) throw new CloudError("Zrušeno."); }
    static void sleep(long ms) { try { Thread.sleep(ms); } catch (InterruptedException e) { Thread.currentThread().interrupt(); } }

    // ---------------------------------------------------------------- přihlášení v prohlížeči
    static String rnd(int n) { byte[] b = new byte[n]; new SecureRandom().nextBytes(b); return b64(b); }
    static String b64(byte[] b) { return Base64.getUrlEncoder().withoutPadding().encodeToString(b); }

    interface MakeUrl { String of(int port, String state); }

    private static String page(String text, String script) {
        return "<!doctype html><html lang=cs><meta charset=utf-8><meta name=viewport content='width=device-width'><title>Časová osa</title>"
            + "<body style='font:18px sans-serif;background:#0d1014;color:#e8ebf0;display:grid;place-items:center;height:90vh;text-align:center;margin:0'><div><h2>" + text
            + "</h2><p><a style='display:inline-block;background:#14b8a6;color:#fff;text-decoration:none;border-radius:10px;padding:14px 22px;font-size:19px' href='casovaosa://zpet'>Vrátit se do Časové osy</a></div><script>" + script + "</script>";
    }

    static Map<String, String> params(String q) throws IOException {
        Map<String, String> m = new HashMap<>();
        if (q != null) for (String kv : q.split("&")) {
            int i = kv.indexOf('=');
            if (i > 0) try { m.put(kv.substring(0, i), URLDecoder.decode(kv.substring(i + 1), "UTF-8")); } catch (IllegalArgumentException ignored) { }
        }
        return m;
    }

    private static boolean ours(Map<String, String> q, String state) {
        String st = q.get("state");
        return st != null && MessageDigest.isEqual(st.getBytes(StandardCharsets.UTF_8), state.getBytes(StandardCharsets.UTF_8)) && (q.containsKey("code") || q.containsKey("access_token") || q.containsKey("error"));
    }

    private static Map<String, String> checked(Map<String, String> q, int port) throws CloudError {
        if (q.containsKey("error")) throw new CloudError(q.get("error_description") != null ? q.get("error_description") : "Přístup nebyl povolen.");
        q.put("port", "" + port);
        return q;
    }

    /** Přihlášení přímo v aplikaci: nepotřebuje prohlížeč ani čekání na pozadí. */
    static Map<String, String> appLogin(MakeUrl mk, Opener open) throws IOException {
        String state = rnd(16), u = open.webLogin(mk.of(53682, state));
        if (u == null) throw new CloudError("Přihlášení bylo zrušeno.");
        int i = u.indexOf('#') >= 0 && u.indexOf("access_token") > u.indexOf('#') ? u.indexOf('#') : u.indexOf('?');
        Map<String, String> q = params(i < 0 ? "" : u.substring(i + 1).split("#")[0]);
        if (!ours(q, state)) throw new CloudError("Přihlášení vrátilo neplatnou odpověď.");
        return checked(q, 53682);
    }

    /** Otevře přihlášení v prohlížeči a počká na odpověď na adrese localhost v tomhle zařízení. Vrací údaje a pod klíčem „port“ použitý port. */
    static Map<String, String> browserLogin(int port, MakeUrl mk, Opener open, AtomicBoolean cancel, int seconds) throws IOException {
        String state = rnd(16);
        ServerSocket srv;
        try { srv = new ServerSocket(port, 8, InetAddress.getByName("127.0.0.1")); }
        catch (IOException e) { throw new CloudError("Port " + port + " pro přihlášení je obsazený. Neběží právě přihlášení v jiné aplikaci?"); }
        try {
            srv.setSoTimeout(400);
            open.open(mk.of(srv.getLocalPort(), state));
            long end = System.currentTimeMillis() + seconds * 1000L;
            while (true) {
                if (cancel.get()) throw new CloudError("Přihlášení bylo zrušeno.");
                if (System.currentTimeMillis() > end) throw new CloudError("Prohlížeč přihlášení nepředal. Zkuste „Přihlásit v aplikaci“.");
                Map<String, String> q;
                try (Socket s = srv.accept()) { s.setSoTimeout(2000); q = answer(s, state); }
                catch (IOException | RuntimeException e) { continue; }          // vypršení čekání nebo rozbité spojení, přijde další
                if (q != null) return checked(q, srv.getLocalPort());
            }
        } finally { srv.close(); }
    }

    /** Údaje se berou rovnou z adresy. Jen pCloud je dává za znak #, ten prohlížeč neposílá, a tak ho předá skript. */
    private static Map<String, String> answer(Socket s, String state) throws IOException {
        InputStream in = new java.io.BufferedInputStream(s.getInputStream());
        String[] l = Net.line(in).split(" ");
        try { while (!Net.line(in).isEmpty()) { } } catch (IOException ignored) { }
        String path = l.length > 1 && l[0].equals("GET") ? l[1] : "/ne";
        int i = path.indexOf('?');
        String p = i < 0 ? path : path.substring(0, i);
        Map<String, String> q = p.equals("/") || p.equals("/cb") ? params(i < 0 ? "" : path.substring(i + 1)) : new HashMap<String, String>();
        boolean ok = ours(q, state), root = !ok && p.equals("/") && i < 0;
        byte[] b = (ok ? page(q.containsKey("error") ? "Přihlášení se nepovedlo." : "Skoro hotovo. Vraťte se do aplikace, připojení se tam dokončí.", "history.replaceState(null,'','/hotovo');location.href='casovaosa://zpet'")
            : root ? page("Dokončuji přihlášení…", "if(location.hash.length>1)location.replace('/cb?'+location.hash.slice(1))") : "").getBytes(StandardCharsets.UTF_8);
        try {
            OutputStream o = s.getOutputStream();
            o.write(("HTTP/1.1 " + (ok || root ? "200 OK" : "404 Not Found") + "\r\nContent-Type: text/html; charset=utf-8\r\nContent-Length: " + b.length
                + "\r\nCache-Control: no-store\r\nReferrer-Policy: no-referrer\r\nConnection: close\r\n\r\n").getBytes(StandardCharsets.UTF_8));
            o.write(b);
            o.flush();
        } catch (IOException e) { if (!ok) throw e; }           // odpověď už máme, stránka není podstatná
        return ok ? q : null;
    }

    interface Call<T> { T run() throws IOException; }

    /** Po návratu z prohlížeče může chvíli trvat, než systém aplikaci zase pustí k internetu. */
    static <T> T patient(Call<T> c, AtomicBoolean cancel) throws IOException {
        for (int n = 0; ; n++) try { return c.run(); } catch (CloudError e) { if (e.code != 0 || n >= 8 || cancel.get()) throw e; sleep(1500); }
    }

    // ================================================================ OneDrive
    static final class OneDrive extends Cloud {
        static String AUTH = "https://login.microsoftonline.com/common/oauth2/v2.0";
        static final String CLIENT = "e42f2a6e-a6ac-4eb8-8a51-2e8083291ecc", SCOPE = "Files.ReadWrite offline_access";
        static String GRAPH = "https://graph.microsoft.com/v1.0";
        private static final int CHUNK = 16 * 327680;
        String access;
        long until;

        OneDrive(File dir) { super("od", "OneDrive", true, dir); }

        void login(boolean app, Opener open, final AtomicBoolean cancel) throws IOException {
            final String ver = rnd(48), ch;
            try { ch = b64(MessageDigest.getInstance("SHA-256").digest(ver.getBytes(StandardCharsets.UTF_8))); } catch (java.security.NoSuchAlgorithmException e) { throw new IOException(e); }
            MakeUrl mk = new MakeUrl() { public String of(int port, String state) {
                return AUTH + "/authorize?" + Net.form("client_id", CLIENT, "response_type", "code", "redirect_uri", "http://localhost:" + port, "response_mode", "query", "scope", SCOPE,
                    "state", state, "code_challenge", ch, "code_challenge_method", "S256", "prompt", "select_account");
            } };
            final Map<String, String> q = app ? appLogin(mk, open) : browserLogin(0, mk, open, cancel, 600);
            open.waitBack(cancel);
            Map<String, Object> t = patient(new Call<Map<String, Object>>() { public Map<String, Object> run() throws IOException {
                return token("grant_type", "authorization_code", "code", "" + q.get("code"), "redirect_uri", "http://localhost:" + q.get("port"), "code_verifier", ver);
            } }, cancel);
            if (t.get("refresh_token") == null) throw new CloudError("Microsoft nevrátil trvalé přihlášení.");
            save(Json.obj("refresh", t.get("refresh_token"), "user", ""));
            Map<String, Object> u = Json.obj();
            try { u = Json.map(Json.map(api("/me/drive?$select=owner").get("owner")).get("user")); } catch (CloudError ignored) { }      // jméno účtu je jen ozdoba
            save(Json.obj("refresh", acc.get("refresh"), "user", u.get("email") != null ? u.get("email") : Json.str(u.get("displayName"))));
        }

        private Map<String, Object> token(String... kv) throws IOException {
            Map<String, Object> t = Net.request(AUTH + "/token", "POST", Body.of(Net.form("client_id", CLIENT, "scope", SCOPE) + "&" + Net.form(kv)), null, "Content-Type", "application/x-www-form-urlencoded").json();
            access = Json.str(t.get("access_token"));
            until = System.currentTimeMillis() + (long) (Json.num(t.get("expires_in")) - 120) * 1000;
            return t;
        }

        private synchronized String token() throws IOException {
            if (!logged()) throw new CloudError("OneDrive není připojený.", 401);
            if (System.currentTimeMillis() > until) {
                Map<String, Object> t;
                try { t = token("grant_type", "refresh_token", "refresh_token", a("refresh")); }
                catch (CloudError e) { if (e.code == 400) throw new CloudError("Přihlášení k OneDrivu vypršelo, připojte ho znovu.", 401); throw e; }
                if (t.get("refresh_token") != null) save(Json.obj("refresh", t.get("refresh_token"), "user", a("user")));
            }
            return access;
        }

        private Map<String, Object> api(String url) throws IOException { return api(url, "GET", null, null); }

        private Map<String, Object> api(String url, String method, Body body, String type) throws IOException {
            String u = url.startsWith(GRAPH + "/") ? url : GRAPH + url;
            for (int n = 0; ; n++) {
                try {
                    String au = "Bearer " + token();
                    return (type == null ? Net.request(u, method, body, null, "Authorization", au) : Net.request(u, method, body, null, "Authorization", au, "Content-Type", type)).json();
                } catch (CloudError e) {
                    if (e.code == 401 && n == 0 && logged()) until = 0;
                    else if ((e.code == 429 || e.code == 503 || e.code == 504) && n < 3) sleep(1000L * Math.min(30, e.retry != null && e.retry.matches("\\d{1,4}") ? Integer.parseInt(e.retry) : 1 << n));
                    else throw e;
                }
            }
        }

        private static String p(String path) { String x = Net.path(path); return x.isEmpty() ? "/me/drive/root" : "/me/drive/root:/" + x + ":"; }

        @Override List<String> folders(String path) throws IOException {
            List<String> l = new ArrayList<>();
            for (String u = p(path) + "/children?$top=500&$select=name,folder"; u != null; ) {
                Map<String, Object> d = api(u);
                for (Object i : Json.list(d.get("value"))) if (Json.map(i).get("folder") != null) l.add(Json.str(Json.map(i).get("name")));
                u = (String) d.get("@odata.nextLink");
            }
            return sorted(l);
        }

        @Override List<Photos.Pic> photos(String path, Tick tick, AtomicBoolean cancel) throws IOException {
            List<Photos.Pic> out = new ArrayList<>();
            ArrayDeque<String> todo = new ArrayDeque<>();
            todo.add(Json.str(api(p(path) + "?$select=id").get("id")));
            while (!todo.isEmpty()) for (String u = "/me/drive/items/" + todo.poll() + "/children?$top=200"; u != null; ) {
                Map<String, Object> d = api(u);
                for (Object o : Json.list(d.get("value"))) {
                    stop(cancel);
                    Map<String, Object> i = Json.map(o), loc = Json.map(i.get("location"));
                    if (i.get("folder") != null) { todo.add(Json.str(i.get("id"))); continue; }
                    String mime = Json.str(Json.map(i.get("file")).get("mimeType"));
                    if (!mime.startsWith("image/") && !mime.startsWith("video/")) continue;
                    tick.hit();
                    Object h = Json.map(Json.map(i.get("file")).get("hashes")).get("quickXorHash");
                    Photos.Pic p = new Photos.Pic("od:" + i.get("id"), Json.str(i.get("name")), mime.startsWith("video/"), Json.obj("id", i.get("id"), "web", i.get("webUrl"), "hash", h != null ? h : Json.str(i.get("cTag"))));
                    p.url = (String) i.get("@microsoft.graph.downloadUrl");
                    p.taken = Json.map(i.get("photo")).get("takenDateTime");
                    double la = Json.num(loc.get("latitude")), lo = Json.num(loc.get("longitude"));
                    if (la != 0 || lo != 0) { p.la = la; p.lo = lo; }
                    p.head = p.taken == null || p.la == null;      // OneDrive u osobních účtů často vrací údaje prázdné
                    out.add(p);
                }
                u = (String) d.get("@odata.nextLink");
            }
            return out;
        }

        @Override String fileUrl(Map<String, Object> ref) throws IOException {
            Object u = api("/me/drive/items/" + ref.get("id")).get("@microsoft.graph.downloadUrl");
            if (u == null) throw new CloudError("Soubor nejde stáhnout.", 404);
            return u.toString();
        }

        @Override byte[] thumb(Map<String, Object> ref, boolean big) throws IOException {
            String want = big ? "c1600x1600" : "c400x400";
            String[] keys = big ? new String[]{want, "large", "medium"} : new String[]{want, "medium", "large", "small"};
            for (String q : new String[]{"?select=" + want, ""}) {
                List<Object> v;
                try { v = Json.list(api("/me/drive/items/" + ref.get("id") + "/thumbnails" + q).get("value")); }
                catch (CloudError e) { if (e.code == 401) throw e; continue; }
                Map<String, Object> m = v.isEmpty() ? Json.obj() : Json.map(v.get(0));
                for (String k : keys) {
                    Object u = Json.map(m.get(k)).get("url");
                    if (u != null) try { byte[] b = Net.request(u.toString(), "GET", null, null).body; if (Net.isImage(b)) return b; } catch (CloudError ignored) { }
                }
            }
            throw new CloudError("Náhled není k dispozici.", 404);
        }

        @Override String stat(String path) throws IOException {
            try {
                Map<String, Object> i = api(p(path) + "?$select=id,cTag,eTag");
                return Json.str(i.get("cTag") != null ? i.get("cTag") : i.get("eTag") != null ? i.get("eTag") : i.get("id"));
            } catch (CloudError e) { if (e.code == 404) return null; throw e; }
        }

        @Override void download(String path, File into) throws IOException {
            Object u = api(p(path)).get("@microsoft.graph.downloadUrl");
            if (u == null) throw new CloudError("Databázi se nepodařilo stáhnout.");
            Net.request(u.toString(), "GET", null, into);
        }

        @Override void mkdir(String path) throws IOException {
            String cur = "";
            for (String x : parts(path)) {
                String nxt = join(cur, x);
                if (stat(nxt) == null) api(p(cur) + "/children", "POST", Body.of(Json.write(Json.obj("name", x, "folder", Json.obj(), "@microsoft.graph.conflictBehavior", "fail"))), JS);
                cur = nxt;
            }
        }

        @Override void put(String folder, String name, File f) throws IOException {
            String p = p(join(folder, name));
            long n = f.length();
            if (n < 3_500_000) { api(p + "/content", "PUT", Body.of(f, 0, n), "application/octet-stream"); return; }
            String u = Json.str(api(p + "/createUploadSession", "POST", Body.of(Json.write(Json.obj("item", Json.obj("@microsoft.graph.conflictBehavior", "replace")))), JS).get("uploadUrl"));
            for (long a = 0; a < n; a += CHUNK) {
                long k = Math.min(CHUNK, n - a);
                Net.request(u, "PUT", Body.of(f, a, k), null, "Content-Range", "bytes " + a + "-" + (a + k - 1) + "/" + n, "Content-Type", "application/octet-stream");
            }
        }
    }

    // ================================================================ pCloud
    static final class PCloud extends Cloud {
        static final String CLIENT = "FP1Y84oXQ18", REDIRECT = "http://localhost:53682/";
        static String SCHEME = "https";

        PCloud(File dir) { super("pc", "pCloud", true, dir); }

        void login(boolean app, Opener open, final AtomicBoolean cancel) throws IOException {
            MakeUrl mk = new MakeUrl() { public String of(int port, String state) {
                return "https://my.pcloud.com/oauth2/authorize?" + Net.form("client_id", CLIENT, "response_type", "token", "redirect_uri", REDIRECT, "state", state);
            } };
            Map<String, String> q = app ? appLogin(mk, open) : browserLogin(53682, mk, open, cancel, 600);
            open.waitBack(cancel);
            String host = q.get("hostname") != null ? q.get("hostname") : "2".equals(q.get("locationid")) ? "eapi.pcloud.com" : "api.pcloud.com";
            if (!host.equals("api.pcloud.com") && !host.equals("eapi.pcloud.com") || q.get("access_token") == null) throw new CloudError("pCloud nevrátil platné přihlášení.");
            save(Json.obj("token", q.get("access_token"), "host", host, "user", ""));
            try { Map<String, Object> who = patient(new Call<Map<String, Object>>() { public Map<String, Object> run() throws IOException { return api("userinfo"); } }, cancel); save(Json.obj("token", q.get("access_token"), "host", host, "user", Json.str(who.get("email")))); }
            catch (IOException e) { logout(); throw e; }
        }

        private Map<String, Object> api(String method, String... kv) throws IOException {
            if (!logged()) throw new CloudError("pCloud není připojený.", 401);
            String body = Net.form("access_token", a("token")) + (kv.length > 0 ? "&" + Net.form(kv) : "");
            for (int n = 0; ; n++) {
                Map<String, Object> d = Net.request(SCHEME + "://" + a("host") + "/" + method, "POST", Body.of(body), null, "Content-Type", "application/x-www-form-urlencoded").json();
                int r = d.get("result") == null ? -1 : (int) Json.num(d.get("result"));
                if (r == 0) return d;
                if ((r == 4000 || r == 5000 || r == 5001) && n < 3) { sleep(1000L << n); continue; }
                if (r == 1000 || r == 2000 || r == 2094 || r == 2095) throw new CloudError("Přihlášení k pCloudu vypršelo, připojte ho znovu.", 401);
                boolean none = r == 2002 || r == 2005 || r == 2009 || r == 2010 || r == 2055;
                throw new CloudError(d.get("error") != null ? Json.str(d.get("error")) : "pCloud: chyba " + r, none ? 404 : r);
            }
        }

        private static String p(String path) { StringBuilder b = new StringBuilder(); for (String x : parts(path)) b.append('/').append(x); return b.length() == 0 ? "/" : b.toString(); }

        @Override List<String> folders(String path) throws IOException {
            List<String> l = new ArrayList<>();
            for (Object i : Json.list(Json.map(api("listfolder", "path", p(path), "nofiles", "1").get("metadata")).get("contents"))) if (Json.yes(Json.map(i).get("isfolder"))) l.add(Json.str(Json.map(i).get("name")));
            return sorted(l);
        }

        @Override List<Photos.Pic> photos(String path, Tick tick, AtomicBoolean cancel) throws IOException {
            List<Photos.Pic> out = new ArrayList<>();
            ArrayDeque<Object> todo = new ArrayDeque<>();
            todo.add(api("listfolder", "path", p(path), "recursive", "1").get("metadata"));
            while (!todo.isEmpty()) for (Object o : Json.list(Json.map(todo.poll()).get("contents"))) {
                stop(cancel);
                Map<String, Object> i = Json.map(o);
                int cat = (int) Json.num(i.get("category"));
                if (Json.yes(i.get("isfolder"))) todo.add(i);
                else if (cat == 1 || cat == 2) {
                    tick.hit();
                    Photos.Pic p = new Photos.Pic("pc:" + i.get("fileid"), Json.str(i.get("name")), cat == 2, Json.obj("id", i.get("fileid"), "hash", Json.str(i.get("hash"))));
                    p.head = true;
                    out.add(p);
                }
            }
            return out;
        }

        private String link(Object fileid) throws IOException {
            Map<String, Object> d = api("getfilelink", "fileid", fileid.toString());
            return SCHEME + "://" + Json.list(d.get("hosts")).get(0) + d.get("path");
        }

        @Override String fileUrl(Map<String, Object> ref) throws IOException { return link(ref.get("id")); }

        @Override byte[] thumb(Map<String, Object> ref, boolean big) throws IOException {
            Res r = Net.request(SCHEME + "://" + a("host") + "/getthumb", "POST", Body.of(Net.form("access_token", a("token"), "fileid", Json.str(ref.get("id")), "size", big ? "1600x1024" : "400x400")), null, "Content-Type", "application/x-www-form-urlencoded");
            if (!Net.isImage(r.body)) throw new CloudError("Náhled není k dispozici.", 404);
            return r.body;
        }

        @Override String stat(String path) throws IOException {
            try {
                Map<String, Object> m = Json.map(api("stat", "path", p(path)).get("metadata"));
                return Json.str(m.get("hash") != null ? m.get("hash") : m.get("modified"));
            } catch (CloudError e) { if (e.code == 404) return null; throw e; }
        }

        @Override void download(String path, File into) throws IOException { Net.request(link(Json.map(api("stat", "path", p(path)).get("metadata")).get("fileid")), "GET", null, into); }

        private String folderId(String path) throws IOException {
            String id = "0", cur = "";
            for (String x : parts(path)) { cur += "/" + x; id = Json.str(Json.map(api("createfolderifnotexists", "path", cur).get("metadata")).get("folderid")); }
            return id;
        }

        @Override void mkdir(String path) throws IOException { folderId(path); }

        @Override void put(String folder, String name, File f) throws IOException {
            String bd = "----casovaosa" + rnd(9);
            Body b = Body.of(f, 0, f.length());
            b.before = ("--" + bd + "\r\nContent-Disposition: form-data; name=\"file\"; filename=\"" + name + "\"\r\nContent-Type: application/octet-stream\r\n\r\n").getBytes(StandardCharsets.UTF_8);
            b.after = ("\r\n--" + bd + "--\r\n").getBytes(StandardCharsets.UTF_8);
            Map<String, Object> d = Net.request(SCHEME + "://" + a("host") + "/uploadfile?" + Net.form("folderid", folderId(folder), "filename", name, "nopartial", "1", "access_token", a("token")),
                "POST", b, null, "Content-Type", "multipart/form-data; boundary=" + bd).json();
            if (Json.num(d.get("result")) != 0) throw new CloudError(d.get("error") != null ? Json.str(d.get("error")) : "Databázi se nepodařilo nahrát.");
        }
    }

    // ================================================================ vlastní server
    static final class Dav extends Cloud {
        Dav(File dir) { super("dav", "Server (WebDAV)", false, dir); }

        void login(String url, String user, String password) throws IOException {
            url = url.trim().replaceAll("/+$", "");
            URL u;
            try { u = new URL(url); } catch (java.net.MalformedURLException e) { throw new CloudError("Adresa serveru musí začínat https://"); }
            if (!u.getProtocol().matches("https?") || u.getHost().isEmpty() || u.getUserInfo() != null) throw new CloudError("Adresa serveru musí začínat https://");
            if (u.getProtocol().equals("http") && !Net.isLan(u.getHost())) throw new CloudError("Přes nezabezpečené http jde připojit jen server v domácí síti. Použijte https://");
            Map<String, Object> old = acc;
            acc = Json.obj("url", url, "user", user, "password", password);
            try { folders(""); } catch (IOException e) { acc = old; throw e; }
            save(acc);
        }

        private Res req(String path, String method, Body body, File into, String... head) throws IOException {
            if (!logged()) throw new CloudError("Server není připojený.", 401);
            String p = Net.path(path);
            if (!p.isEmpty() && path.endsWith("/")) p += "/";
            String[] h = new String[head.length + 2];
            h[0] = "Authorization";
            h[1] = "Basic " + Base64.getEncoder().encodeToString((a("user") + ":" + a("password")).getBytes(StandardCharsets.UTF_8));
            System.arraycopy(head, 0, h, 2, head.length);
            Res r = Net.dav(a("url") + "/" + p, method, body, into, h);
            if (r.code >= 300) throw new CloudError(r.code == 401 || r.code == 403 ? "Server odmítl jméno nebo heslo." : "Server odpověděl chybou " + r.code + ".", r.code);
            return r;
        }

        @Override List<String> folders(String path) throws IOException {
            Res r = req(path + "/", "PROPFIND", Body.of("<?xml version=\"1.0\"?><d:propfind xmlns:d=\"DAV:\"><d:prop><d:resourcetype/></d:prop></d:propfind>"), null, "Depth", "1", "Content-Type", "application/xml; charset=utf-8");
            final List<String> me = parts(dec(new URL(a("url")).getPath()) + "/" + path), out = new ArrayList<>();
            try {
                SAXParserFactory f = SAXParserFactory.newInstance();
                f.setNamespaceAware(true);
                f.newSAXParser().parse(new java.io.ByteArrayInputStream(r.body), new DefaultHandler() {
                    StringBuilder t;
                    String href;
                    boolean dir;
                    @Override public org.xml.sax.InputSource resolveEntity(String a, String s) { return new org.xml.sax.InputSource(new java.io.StringReader("")); }
                    @Override public void startElement(String u, String n, String q, Attributes a) {
                        if (n.equals("response")) { href = null; dir = false; } else if (n.equals("href") && href == null) t = new StringBuilder(); else if (n.equals("collection")) dir = true;
                    }
                    @Override public void characters(char[] c, int s, int l) { if (t != null) t.append(c, s, l); }
                    @Override public void endElement(String u, String n, String q) {
                        if (n.equals("href") && t != null) { href = t.toString().trim(); t = null; }
                        else if (n.equals("response") && dir && href != null) {
                            List<String> h = parts(dec(href.replaceFirst("^https?://[^/]+", "")));
                            if (!h.isEmpty() && !h.equals(me)) out.add(h.get(h.size() - 1));
                        }
                    }
                });
            } catch (SAXException | javax.xml.parsers.ParserConfigurationException e) { throw new CloudError("Na této adrese není WebDAV."); }
            return sorted(out);
        }

        private static String dec(String s) { try { return URLDecoder.decode(s.replace("+", "%2B"), "UTF-8"); } catch (java.io.UnsupportedEncodingException | IllegalArgumentException e) { return s; } }

        @Override String stat(String path) throws IOException {
            try { Res r = req(path, "HEAD", null, null); return r.head.get("ETag") != null ? r.head.get("ETag") : r.head.get("Last-Modified") != null ? r.head.get("Last-Modified") : "?"; }
            catch (CloudError e) { if (e.code == 404) return null; throw e; }
        }

        @Override void download(String path, File into) throws IOException { req(path, "GET", null, into); }

        @Override void mkdir(String path) throws IOException {
            String cur = "";
            for (String x : parts(path)) {
                cur = join(cur, x);
                try { req(cur + "/", "MKCOL", null, null); }
                catch (CloudError e) { if (e.code != 405 && e.code != 301 && !(e.code == 403 && stat(cur) != null)) throw e; }     // 405 = už existuje
            }
        }

        @Override void put(String folder, String name, File f) throws IOException { req(join(folder, name), "PUT", Body.of(f, 0, f.length()), null, "Content-Type", "application/octet-stream"); }
    }
}
