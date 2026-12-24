package cz.marek.casovaosa;

import java.io.BufferedInputStream;
import java.io.ByteArrayOutputStream;
import java.io.EOFException;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.net.URL;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.util.Locale;
import java.util.Map;
import java.util.TreeMap;
import javax.net.ssl.SSLParameters;
import javax.net.ssl.SSLSocket;
import javax.net.ssl.SSLSocketFactory;

/** HTTP bez knihoven. Cloudy jdou přes HttpURLConnection, WebDAV přes vlastní spojení, protože ta třída neumí PROPFIND. */
final class Net {
    static String UA = "CasovaOsa (Android; +https://github.com/krovak1/casovaosa-android)";

    static final class CloudError extends IOException {
        final int code;
        String retry;
        CloudError(String m) { this(m, 0); }
        CloudError(String m, int code) { super(m); this.code = code; }
    }

    static final class Res {
        int code;
        byte[] body = new byte[0];
        final Map<String, String> head = new TreeMap<>(String.CASE_INSENSITIVE_ORDER);
        String type() { String t = head.get("Content-Type"); return t == null ? "" : t; }
        Map<String, Object> json() throws IOException { return Json.map(Json.parse(body.length == 0 ? "{}" : new String(body, StandardCharsets.UTF_8))); }
    }

    static String enc(String s) {
        try { return URLEncoder.encode(s, "UTF-8").replace("+", "%20"); } catch (java.io.UnsupportedEncodingException e) { throw new RuntimeException(e); }
    }

    static String path(String p) {
        StringBuilder b = new StringBuilder();
        for (String x : p.split("/")) if (!x.isEmpty()) b.append(b.length() > 0 ? "/" : "").append(enc(x));
        return b.toString();
    }

    static String form(String... kv) {
        StringBuilder b = new StringBuilder();
        for (int i = 0; i < kv.length; i += 2) b.append(i > 0 ? "&" : "").append(enc(kv[i])).append('=').append(enc(kv[i + 1]));
        return b.toString();
    }

    static void copy(InputStream in, OutputStream out, long max) throws IOException {
        byte[] b = new byte[1 << 16];
        for (int n; max > 0 && (n = in.read(b, 0, (int) Math.min(b.length, max))) > 0; max -= n) out.write(b, 0, n);
    }

    static byte[] all(InputStream in, long max) throws IOException {
        ByteArrayOutputStream o = new ByteArrayOutputStream();
        if (in != null) copy(in, o, max);
        return o.toByteArray();
    }

    /** Tělo požadavku: bajty, nebo kus souboru. */
    static final class Body {
        byte[] bytes, before = new byte[0], after = new byte[0];
        File file;
        long from, size;
        static Body of(String s) { Body b = new Body(); b.bytes = s.getBytes(StandardCharsets.UTF_8); return b; }
        static Body of(File f, long from, long size) { Body b = new Body(); b.file = f; b.from = from; b.size = size; return b; }
        long length() { return bytes != null ? bytes.length : before.length + size + after.length; }
        void write(OutputStream o) throws IOException {
            if (bytes != null) { o.write(bytes); return; }
            o.write(before);
            try (FileInputStream in = new FileInputStream(file)) { in.getChannel().position(from); copy(in, o, size); }
            o.write(after);
        }
    }

    /** into: kam uložit odpověď, null = do paměti (nejvýš 40 MB). head: dvojice název, hodnota. */
    static Res request(String url, String method, Body body, File into, String... head) throws IOException {
        HttpURLConnection c = null;
        try {
            c = (HttpURLConnection) new URL(url).openConnection();
            c.setConnectTimeout(20000);
            c.setReadTimeout(120000);
            c.setRequestMethod(method);
            c.setRequestProperty("User-Agent", UA);
            // přesměrování jen bez přihlašovacích údajů, aby token neodešel jinam
            boolean auth = false;
            for (int i = 0; i < head.length; i += 2) { c.setRequestProperty(head[i], head[i + 1]); auth |= head[i].equals("Authorization"); }
            c.setInstanceFollowRedirects(!auth);
            if (body != null) {
                c.setDoOutput(true);
                c.setFixedLengthStreamingMode(body.length());
                try (OutputStream o = c.getOutputStream()) { body.write(o); }
            }
            Res r = new Res();
            r.code = c.getResponseCode();
            for (Map.Entry<String, java.util.List<String>> e : c.getHeaderFields().entrySet()) if (e.getKey() != null) r.head.put(e.getKey(), e.getValue().get(0));
            if (r.code >= 300) {
                String m = "";
                try {
                    Map<String, Object> j = Json.map(Json.parse(new String(all(c.getErrorStream(), 20000), StandardCharsets.UTF_8)));
                    m = j.get("error_description") != null ? Json.str(j.get("error_description")) : j.get("error") instanceof Map ? Json.str(Json.map(j.get("error")).get("message")) : Json.str(j.get("error"));
                } catch (IOException ignored) { }
                CloudError e = new CloudError(m.isEmpty() ? "Server odpověděl chybou " + r.code + "." : m.split("\n")[0].trim(), r.code);
                e.retry = c.getHeaderField("Retry-After");
                throw e;
            }
            try (InputStream in = c.getInputStream()) {
                if (into != null) try (FileOutputStream o = new FileOutputStream(into)) { copy(in, o, Long.MAX_VALUE); }
                else r.body = all(in, 40_000_000);
            }
            return r;
        } catch (CloudError e) { throw e;
        } catch (IOException e) { throw new CloudError("Nepodařilo se připojit k internetu nebo ke cloudu (" + e.getClass().getSimpleName() + ").");
        } finally { if (c != null) c.disconnect(); }
    }

    /** Jen začátek souboru. I když server Range neumí, přečte se nejvýš n bajtů a spojení se zavře. */
    static byte[] first(String url, int n) throws IOException {
        HttpURLConnection c = null;
        try {
            c = (HttpURLConnection) new URL(url).openConnection();
            c.setConnectTimeout(20000);
            c.setReadTimeout(40000);
            c.setRequestProperty("User-Agent", UA);
            c.setRequestProperty("Range", "bytes=0-" + (n - 1));
            int code = c.getResponseCode();
            if (code >= 300) { CloudError e = new CloudError("Server odpověděl chybou " + code + ".", code); e.retry = c.getHeaderField("Retry-After"); throw e; }
            try (InputStream in = c.getInputStream()) { return all(in, n); }
        } catch (CloudError e) { throw e;
        } catch (IOException e) { throw new CloudError("Nepodařilo se připojit ke cloudu (" + e.getClass().getSimpleName() + ").");
        } finally { if (c != null) c.disconnect(); }
    }

    static boolean isImage(byte[] b) {
        return b != null && b.length > 3 && (b[0] == (byte) 0xFF && b[1] == (byte) 0xD8 && b[2] == (byte) 0xFF || b[0] == (byte) 0x89 && b[1] == 'P' || b[0] == 'G' && b[1] == 'I' && b[2] == 'F' || b.length > 12 && b[8] == 'W' && b[9] == 'E' && b[10] == 'B');
    }

    /** Jeden požadavek na server WebDAV. Přesměrování nesleduje, jen vrátí stavový kód. */
    static Res dav(String url, String method, Body body, File into, String... head) throws IOException {
        URL u = new URL(url);
        boolean tls = u.getProtocol().equals("https");
        int port = u.getPort() > 0 ? u.getPort() : tls ? 443 : 80;
        Socket s = new Socket();
        try {
            s.connect(new InetSocketAddress(u.getHost(), port), 15000);
            s.setSoTimeout(120000);
            if (tls) {
                SSLSocket t = (SSLSocket) ((SSLSocketFactory) SSLSocketFactory.getDefault()).createSocket(s, u.getHost(), port, true);
                SSLParameters p = t.getSSLParameters();
                p.setEndpointIdentificationAlgorithm("HTTPS");      // ověří i jméno serveru v certifikátu
                t.setSSLParameters(p);
                t.startHandshake();
                s = t;
            }
            StringBuilder h = new StringBuilder(method).append(' ').append(u.getFile().isEmpty() ? "/" : u.getFile()).append(" HTTP/1.1\r\nHost: ").append(u.getHost());
            if (u.getPort() > 0) h.append(':').append(port);
            h.append("\r\nUser-Agent: ").append(UA).append("\r\nConnection: close\r\nAccept-Encoding: identity\r\n");
            for (int i = 0; i < head.length; i += 2) h.append(head[i]).append(": ").append(head[i + 1]).append("\r\n");
            if (body != null) h.append("Content-Length: ").append(body.length()).append("\r\n");
            OutputStream o = s.getOutputStream();
            o.write(h.append("\r\n").toString().getBytes(StandardCharsets.UTF_8));
            if (body != null) try { body.write(o); } catch (IOException e) { /* server mohl odmítnout dřív, rozhodne odpověď */ }
            o.flush();
            BufferedInputStream in = new BufferedInputStream(s.getInputStream(), 1 << 16);
            Res r = new Res();
            do {
                String[] l = line(in).split(" ", 3);
                if (l.length < 2 || !l[0].startsWith("HTTP/")) throw new CloudError("Na této adrese není WebDAV.");
                r.code = Integer.parseInt(l[1]);
                r.head.clear();
                for (String x = line(in); !x.isEmpty(); x = line(in)) { int k = x.indexOf(':'); if (k > 0) r.head.put(x.substring(0, k).trim(), x.substring(k + 1).trim()); }
            } while (r.code == 100);
            if (method.equals("HEAD") || r.code == 204 || r.code == 304) return r;
            OutputStream out = into != null && r.code < 300 ? new FileOutputStream(into) : new ByteArrayOutputStream();
            try {
                if ("chunked".equalsIgnoreCase(r.head.get("Transfer-Encoding"))) {
                    for (long n; (n = Long.parseLong(line(in).split(";")[0].trim(), 16)) > 0; line(in)) exact(in, out, n);
                } else if (r.head.get("Content-Length") != null) exact(in, out, Long.parseLong(r.head.get("Content-Length")));
                else copy(in, out, Long.MAX_VALUE);
            } finally { out.close(); }
            if (out instanceof ByteArrayOutputStream) r.body = ((ByteArrayOutputStream) out).toByteArray();
            return r;
        } catch (CloudError e) { throw e;
        } catch (javax.net.ssl.SSLException e) { throw new CloudError("Server nemá platný certifikát.");
        } catch (IOException | NumberFormatException e) { throw new CloudError("K serveru se nejde připojit (" + e.getClass().getSimpleName() + ").");
        } finally { try { s.close(); } catch (IOException ignored) { } }
    }

    private static void exact(InputStream in, OutputStream out, long n) throws IOException {
        byte[] b = new byte[1 << 16];
        while (n > 0) { int k = in.read(b, 0, (int) Math.min(b.length, n)); if (k < 0) throw new EOFException(); out.write(b, 0, k); n -= k; }
    }

    static String line(InputStream in) throws IOException {
        ByteArrayOutputStream b = new ByteArrayOutputStream();
        for (int c; (c = in.read()) != '\n'; ) { if (c < 0 || b.size() > 16000) throw new EOFException(); if (c != '\r') b.write(c); }
        return b.toString("UTF-8");
    }

    static boolean isLan(String h) {
        h = h.toLowerCase(Locale.ROOT);
        return h.equals("localhost") || h.indexOf('.') < 0 || h.endsWith(".local") || h.endsWith(".lan") || h.endsWith(".home.arpa")
            || h.matches("(10|127|192\\.168|172\\.(1[6-9]|2\\d|3[01]))\\.[\\d.]+");
    }
}
