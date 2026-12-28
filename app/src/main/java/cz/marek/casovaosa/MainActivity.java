package cz.marek.casovaosa;

import android.annotation.SuppressLint;
import android.app.Activity;
import android.app.Dialog;
import android.content.ActivityNotFoundException;
import android.content.DialogInterface;
import android.content.Intent;
import android.content.pm.ApplicationInfo;
import android.graphics.Color;
import android.net.Uri;
import android.os.Bundle;
import android.view.View;
import android.view.ViewGroup;
import android.view.WindowManager;
import android.webkit.CookieManager;
import android.webkit.JavascriptInterface;
import android.webkit.RenderProcessGoneDetail;
import android.webkit.ValueCallback;
import android.webkit.WebResourceRequest;
import android.webkit.WebResourceResponse;
import android.webkit.WebSettings;
import android.webkit.WebView;
import android.webkit.WebViewClient;
import android.widget.LinearLayout;
import android.widget.TextView;
import android.widget.Toast;
import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.util.Collections;
import java.util.HashMap;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.atomic.AtomicLong;

/** Okno aplikace: stejné stránky jako na počítači, data dodává Core. Na síť jde z okna jen mapa OpenStreetMap. */
public final class MainActivity extends Activity {
    static MainActivity current;
    /** Je okno vidět? Na pozadí Android nemusí pustit aplikaci k internetu. */
    static volatile boolean visible;
    private static final String HOST = "osa.localhost", BASE = "https://" + HOST + "/";
    private static final String CSP = "default-src 'none'; script-src 'self'; style-src 'self' 'unsafe-inline'; connect-src 'self'; "
        + "img-src 'self' data: https://tile.openstreetmap.org; base-uri 'none'; form-action 'none'; frame-ancestors 'none'";
    private static final ExecutorService pool = Executors.newCachedThreadPool();
    private static final Object NOTHING = new Object();

    private WebView web;
    private boolean loaded;
    private final AtomicLong ids = new AtomicLong();
    private final Map<String, String> results = new ConcurrentHashMap<>();
    private final LinkedBlockingQueue<Object> answers = new LinkedBlockingQueue<>();

    @SuppressLint({"SetJavaScriptEnabled", "AddJavascriptInterface"})
    @Override protected void onCreate(Bundle state) {
        super.onCreate(state);
        current = this;
        web = new WebView(this);
        web.setBackgroundColor(Color.TRANSPARENT);
        web.setOverScrollMode(View.OVER_SCROLL_NEVER);
        WebSettings s = web.getSettings();
        s.setJavaScriptEnabled(true);
        s.setAllowFileAccess(false);
        s.setAllowContentAccess(false);
        s.setTextZoom(100);
        s.setUserAgentString(s.getUserAgentString() + " " + Net.UA);        // OpenStreetMap chce vědět, která aplikace mapu bere
        if ((getApplicationInfo().flags & ApplicationInfo.FLAG_DEBUGGABLE) != 0) WebView.setWebContentsDebuggingEnabled(true);
        web.addJavascriptInterface(new Bridge(), "Native");
        web.setWebViewClient(new Client());
        setContentView(web, new ViewGroup.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));
        // Android 15+ kreslí i pod lištami, obsah proto odsadíme
        if (android.os.Build.VERSION.SDK_INT >= 35) ((View) web.getParent()).setOnApplyWindowInsetsListener((v, w) -> {
            android.graphics.Insets o = w.getInsets(android.view.WindowInsets.Type.systemBars() | android.view.WindowInsets.Type.displayCutout() | android.view.WindowInsets.Type.ime());
            v.setPadding(o.left, o.top, o.right, o.bottom);
            return android.view.WindowInsets.CONSUMED;
        });
        bars(Json.str(App.core.conf.load().get("theme")));
        web.loadUrl(BASE + "index.html");
        App.core.autosync(3);
        if (state == null) take(getIntent());
    }

    @Override protected void onResume() { super.onResume(); visible = true; Follow.start(getApplicationContext()); }
    @Override protected void onPause() { visible = false; super.onPause(); }

    @Override protected void onNewIntent(Intent i) { super.onNewIntent(i); take(i); }

    @Override protected void onDestroy() {
        if (current == this) current = null;
        answers.offer(NOTHING);
        ((ViewGroup) web.getParent()).removeView(web);
        web.destroy();
        super.onDestroy();
    }

    @Override public void onBackPressed() {
        if (!loaded) { super.onBackPressed(); return; }
        web.evaluateJavascript("window.appBack?appBack():false", new ValueCallback<String>() { @Override public void onReceiveValue(String v) { if (!"true".equals(v)) moveTaskToBack(true); } });
    }

    /** Soubor sdílený z jiné aplikace, třeba Timeline.json hned po exportu. */
    private void take(Intent i) {
        if (i == null) return;
        Uri u = Intent.ACTION_SEND.equals(i.getAction()) ? (Uri) i.getParcelableExtra(Intent.EXTRA_STREAM) : Intent.ACTION_VIEW.equals(i.getAction()) ? i.getData() : null;
        if (u == null || !"content".equals(u.getScheme())) return;
        try {
            Object r = App.core.importNow(Collections.singletonList(App.phone.source(u)));
            if (loaded) web.evaluateJavascript("nativeJob(" + Json.map(r).get("job") + ")", null);     // jinak si úlohu najde okno samo
        } catch (IOException e) { say(e.getMessage()); }
    }

    void keepOn(boolean on) { if (on) getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON); else getWindow().clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON); }

    void say(String t) { Toast.makeText(this, t, Toast.LENGTH_LONG).show(); }

    void bars(String theme) {
        boolean dark = !theme.equals("light") && !theme.equals("mussel");
        int c = Color.parseColor(dark ? "#0D1014" : theme.equals("light") ? "#F3F5F8" : "#F4F2F8");
        getWindow().setStatusBarColor(c);
        getWindow().setNavigationBarColor(c);
        getWindow().getDecorView().setBackgroundColor(c);
        getWindow().getDecorView().setSystemUiVisibility(dark ? 0 : View.SYSTEM_UI_FLAG_LIGHT_STATUS_BAR | 0x10);      // 0x10 = tmavé ikony i dole
    }

    // ---------------------------------------------------------------- otázky na systém, volá je vlákno na pozadí
    synchronized Intent ask(final Intent i) {
        answers.clear();
        runOnUiThread(new Runnable() { @Override public void run() { try { startActivityForResult(i, 1); } catch (ActivityNotFoundException e) { say("V telefonu není správce souborů."); answers.offer(NOTHING); } } });
        Object r = waitFor();
        return r instanceof Intent ? (Intent) r : null;
    }

    synchronized void permit(final String[] p) {
        answers.clear();
        runOnUiThread(new Runnable() { @Override public void run() { requestPermissions(p, 2); } });
        waitFor();
    }

    /** Přihlašovací stránka v samostatném okně, které nemá přístup k datům aplikace. Končí, jakmile se stránka vrátí na localhost. */
    @SuppressLint("SetJavaScriptEnabled")
    synchronized String webLogin(final String url) {
        answers.clear();
        runOnUiThread(new Runnable() { @Override public void run() {
            final Dialog d = new Dialog(MainActivity.this, android.R.style.Theme_Material_Light_NoActionBar);
            LinearLayout box = new LinearLayout(MainActivity.this);
            box.setOrientation(LinearLayout.VERTICAL);
            box.setBackgroundColor(Color.WHITE);
            final TextView at = new TextView(MainActivity.this);
            int p = (int) (14 * getResources().getDisplayMetrics().density);
            at.setPadding(p, p, p, p);
            at.setTextColor(Color.DKGRAY);
            at.setSingleLine();
            final WebView w = new WebView(MainActivity.this);
            w.getSettings().setJavaScriptEnabled(true);
            w.getSettings().setDomStorageEnabled(true);
            w.getSettings().setAllowFileAccess(false);
            w.setWebViewClient(new WebViewClient() {
                private boolean back(Uri u) {
                    if (!"localhost".equals(u.getHost())) return false;
                    answers.offer(u.toString());
                    d.dismiss();
                    return true;
                }
                public boolean shouldOverrideUrlLoading(WebView v, WebResourceRequest r) { return back(r.getUrl()) || !"https".equals(r.getUrl().getScheme()); }
                @Override public void onPageStarted(WebView v, String s, android.graphics.Bitmap i) { if (back(Uri.parse(s))) v.stopLoading(); else at.setText("\uD83D\uDD12 " + Uri.parse(s).getHost()); }
            });
            box.addView(at);
            box.addView(w, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1));
            d.setContentView(box);
            d.getWindow().setSoftInputMode(WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE);
            d.setOnDismissListener(new DialogInterface.OnDismissListener() { @Override public void onDismiss(DialogInterface x) {
                answers.offer(NOTHING);         // zavřeno tlačítkem zpět; po úspěchu už odpověď ve frontě je
                w.destroy();
                CookieManager.getInstance().removeAllCookies(null);
            } });
            d.show();
            w.loadUrl(url);
        } });
        Object r = waitFor();
        return r instanceof String ? (String) r : null;
    }

    private Object waitFor() { try { return answers.take(); } catch (InterruptedException e) { return NOTHING; } }

    @Override protected void onActivityResult(int req, int code, Intent data) { if (req == 1) answers.offer(code == RESULT_OK && data != null ? data : NOTHING); }
    @Override public void onRequestPermissionsResult(int req, String[] p, int[] r) { if (req == 2) answers.offer(NOTHING); }

    // ---------------------------------------------------------------- spojení s oknem
    final class Bridge {
        /** Spustí volání na pozadí; výsledek si okno vyzvedne na /r/id, až dostane nativeDone(id). */
        @JavascriptInterface public String call(final String name, final String args) {
            final String id = "" + ids.incrementAndGet();
            pool.execute(new Runnable() { @Override public void run() {
                results.put(id, App.core.call(name, args));
                runOnUiThread(new Runnable() { @Override public void run() { if (!isDestroyed()) web.evaluateJavascript("nativeDone('" + id + "')", null); } });
            } });
            return id;
        }

        @JavascriptInterface public boolean ready(String id) { return results.containsKey(id); }
    }

    private static WebResourceResponse out(int code, String type, InputStream in) {
        Map<String, String> h = new HashMap<>();
        h.put("Content-Security-Policy", CSP);
        h.put("Referrer-Policy", "origin");
        h.put("Cache-Control", "no-store");
        return new WebResourceResponse(type, type.startsWith("image/") ? null : "utf-8", code, code == 200 ? "OK" : "Not Found", h, in);
    }

    private static WebResourceResponse none() { return out(404, "text/plain", new ByteArrayInputStream(new byte[0])); }

    private final class Client extends WebViewClient {
        @Override public WebResourceResponse shouldInterceptRequest(WebView v, WebResourceRequest r) {
            Uri u = r.getUrl();
            if (!HOST.equals(u.getHost())) return "tile.openstreetmap.org".equals(u.getHost()) && "https".equals(u.getScheme()) ? null : none();
            String p = u.getPath() == null ? "" : u.getPath();
            if (p.startsWith("/r/")) {
                String s = results.remove(p.substring(3));
                return s == null ? none() : out(200, "application/json", new ByteArrayInputStream(s.getBytes(StandardCharsets.UTF_8)));
            }
            if (p.equals("/photo")) {
                final String id = u.getQueryParameter("id");
                final boolean big = "l".equals(u.getQueryParameter("s"));
                if (id == null) return none();
                return out(200, id.startsWith("demo:") ? "image/svg+xml" : "image/jpeg", new Lazy(id, big));
            }
            if (p.contains("..")) return none();
            String t = p.endsWith(".js") ? "text/javascript" : p.endsWith(".css") ? "text/css" : p.endsWith(".svg") ? "image/svg+xml" : p.endsWith(".html") ? "text/html" : null;
            if (t == null) return none();
            try { return out(200, t, getAssets().open("web" + p)); } catch (IOException e) { return none(); }
        }

        @Override public boolean shouldOverrideUrlLoading(WebView v, WebResourceRequest r) { return !HOST.equals(r.getUrl().getHost()); }
        @Override public void onPageFinished(WebView v, String url) { loaded = true; }

        /** Systém sebral oknu paměť: otevřít ho znovu, data jsou v pořádku v databázi. */
        @Override public boolean onRenderProcessGone(WebView v, RenderProcessGoneDetail d) { recreate(); return true; }
    }

    /** Obrázek se načte, až když ho okno začne číst, takže se jich stahuje víc najednou. */
    private static final class Lazy extends InputStream {
        private final String id;
        private final boolean big;
        private InputStream in;

        Lazy(String id, boolean big) { this.id = id; this.big = big; }

        private InputStream in() {
            if (in == null) {
                byte[] b = null;
                try { b = App.core.image(id, big); } catch (IOException | RuntimeException | OutOfMemoryError ignored) { }
                in = new ByteArrayInputStream(b == null ? new byte[0] : b);
            }
            return in;
        }

        @Override public int read() throws IOException { return in().read(); }
        @Override public int read(byte[] b, int o, int l) throws IOException { return in().read(b, o, l); }
        // available() bez načtení: neblokuje vlákno, které odpověď jen přebírá
        @Override public int available() throws IOException { return in == null ? 1 : in.available(); }
    }
}
