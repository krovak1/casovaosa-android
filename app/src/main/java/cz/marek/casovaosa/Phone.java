package cz.marek.casovaosa;

import android.content.ActivityNotFoundException;
import android.content.ClipData;
import android.content.ContentResolver;
import android.content.ContentUris;
import android.content.Context;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.database.Cursor;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.graphics.Matrix;
import android.media.MediaMetadataRetriever;
import android.net.Uri;
import android.os.Build;
import android.provider.MediaStore;
import android.provider.OpenableColumns;
import android.provider.Settings;
import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileNotFoundException;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicBoolean;

/** Fotky v telefonu, výběr souborů a otevírání jiných aplikací. */
final class Phone implements Core.Host {
    private final Context c;

    Phone(Context c) { this.c = c; }

    private static MainActivity window() throws Net.CloudError {
        MainActivity a = MainActivity.current;
        if (a == null) throw new Net.CloudError("Otevřete nejdřív okno aplikace.");
        return a;
    }

    // ---------------------------------------------------------------- soubory
    Core.Src source(final Uri u) {
        String n = u.getLastPathSegment();
        long s = 0;
        try (Cursor q = c.getContentResolver().query(u, new String[]{OpenableColumns.DISPLAY_NAME, OpenableColumns.SIZE}, null, null, null)) {
            if (q != null && q.moveToFirst()) { if (!q.isNull(0)) n = q.getString(0); if (!q.isNull(1)) s = q.getLong(1); }
        } catch (RuntimeException ignored) { }
        final String name = n == null ? "soubor" : n;
        final long size = s;
        return new Core.Src() {
            @Override public String name() { return name; }
            @Override public long size() { return size; }
            @Override public InputStream open() throws IOException { InputStream i = c.getContentResolver().openInputStream(u); if (i == null) throw new FileNotFoundException(name); return i; }
        };
    }

    @Override public List<Core.Src> pickFiles() {
        Intent i = new Intent(Intent.ACTION_OPEN_DOCUMENT).addCategory(Intent.CATEGORY_OPENABLE).setType("*/*").putExtra(Intent.EXTRA_ALLOW_MULTIPLE, true);
        List<Core.Src> l = new ArrayList<>();
        try {
            Intent r = window().ask(i);
            if (r == null) return null;
            ClipData d = r.getClipData();
            if (d != null) for (int k = 0; k < d.getItemCount(); k++) l.add(source(d.getItemAt(k).getUri()));
            else if (r.getData() != null) l.add(source(r.getData()));
        } catch (IOException e) { return null; }
        return l;
    }

    @Override public OutputStream pickSave(String name, String mime) throws IOException {
        Intent r = window().ask(new Intent(Intent.ACTION_CREATE_DOCUMENT).addCategory(Intent.CATEGORY_OPENABLE).setType(mime).putExtra(Intent.EXTRA_TITLE, name));
        return r == null || r.getData() == null ? null : c.getContentResolver().openOutputStream(r.getData());
    }

    // ---------------------------------------------------------------- jiné aplikace
    private void go(final Intent i, final String err) {
        final MainActivity a = MainActivity.current;
        if (a == null) return;
        a.runOnUiThread(new Runnable() { @Override public void run() { try { a.startActivity(i); } catch (ActivityNotFoundException | SecurityException e) { a.say(err); } } });
    }

    @Override public void open(String url) { go(new Intent(Intent.ACTION_VIEW, Uri.parse(url)), "V telefonu není prohlížeč, který by odkaz otevřel."); }
    @Override public void waitBack(AtomicBoolean cancel) {
        for (int i = 0; i < 3000 && !cancel.get() && !MainActivity.visible; i++) Cloud.sleep(200);
        Cloud.sleep(300);
    }
    @Override public String webLogin(String url) { MainActivity a = MainActivity.current; return a == null ? null : a.webLogin(url); }
    @Override public void openLocation() { go(new Intent(Settings.ACTION_LOCATION_SOURCE_SETTINGS), "Nastavení polohy se nepodařilo otevřít."); }
    @Override public void openPhoto(Map<String, Object> ref) {
        go(new Intent(Intent.ACTION_VIEW).setDataAndType(uri(ref), Json.yes(ref.get("video")) ? "video/*" : "image/*").addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION), "Fotku není čím otevřít.");
    }
    @Override public void theme(final String n) { final MainActivity a = MainActivity.current; if (a != null) a.runOnUiThread(new Runnable() { @Override public void run() { a.bars(n); } }); }

    @Override public void busy(final boolean on) { final MainActivity a = MainActivity.current; if (a != null) a.runOnUiThread(new Runnable() { @Override public void run() { a.keepOn(on); } }); }

    // ---------------------------------------------------------------- sledování polohy
    @Override public Map<String, Object> followState() {
        android.location.LocationManager lm = (android.location.LocationManager) c.getSystemService(Context.LOCATION_SERVICE);
        android.os.PowerManager pm = (android.os.PowerManager) c.getSystemService(Context.POWER_SERVICE);
        return Json.obj("on", Json.yes(App.core.conf.load().get("follow")), "run", Follow.running, "fine", Follow.fine(c), "always", Follow.always(c),
            "steps", Build.VERSION.SDK_INT < 29 || has("android.permission.ACTIVITY_RECOGNITION"), "battery", pm.isIgnoringBatteryOptimizations(c.getPackageName()),
            "gps", lm.isProviderEnabled(android.location.LocationManager.GPS_PROVIDER) || lm.isProviderEnabled(android.location.LocationManager.NETWORK_PROVIDER));
    }

    @Override public void follow(boolean on) throws IOException {
        if (!on) { App.core.conf.set("follow", false); App.core.track.flush(); Follow.stop(c); return; }
        MainActivity w = window();
        int api = Build.VERSION.SDK_INT;
        List<String> p = new ArrayList<>(java.util.Arrays.asList("android.permission.ACCESS_FINE_LOCATION", "android.permission.ACCESS_COARSE_LOCATION"));
        if (api >= 29) p.add("android.permission.ACTIVITY_RECOGNITION");
        if (api >= 33) p.add("android.permission.POST_NOTIFICATIONS");
        if (!Follow.fine(c) || api >= 29 && !has("android.permission.ACTIVITY_RECOGNITION") || api >= 33 && !has("android.permission.POST_NOTIFICATIONS")) w.permit(p.toArray(new String[0]));
        if (!Follow.fine(c)) throw new Net.CloudError("Bez povolení k přesné poloze to nejde. Povolit ho jde v nastavení telefonu u aplikace Časová osa.");
        if (!Follow.always(c)) w.permit(new String[]{"android.permission.ACCESS_BACKGROUND_LOCATION"});        // „vždy“ se smí žádat až samostatně
        App.core.conf.set("follow", true);
        if (!((android.os.PowerManager) c.getSystemService(Context.POWER_SERVICE)).isIgnoringBatteryOptimizations(c.getPackageName()))
            w.ask(new Intent("android.settings.REQUEST_IGNORE_BATTERY_OPTIMIZATIONS", Uri.parse("package:" + c.getPackageName())));
        waitBack(new AtomicBoolean());
        Follow.start(c);
        for (int i = 0; i < 20 && !Follow.running; i++) Cloud.sleep(100);
    }

    // ---------------------------------------------------------------- fotky
    @Override public byte[] shrink(byte[] image, int size) {
        BitmapFactory.Options o = new BitmapFactory.Options();
        o.inJustDecodeBounds = true;
        BitmapFactory.decodeByteArray(image, 0, image.length, o);
        int k = 1;
        while (Math.max(o.outWidth, o.outHeight) / (k * 2) >= size) k *= 2;
        o.inJustDecodeBounds = false;
        o.inSampleSize = k;
        Bitmap b = BitmapFactory.decodeByteArray(image, 0, image.length, o);
        return b == null ? null : jpeg(b, size, Photos.rotation(image));
    }

    private static byte[] jpeg(Bitmap b, int size, int turn) {
        float s = Math.min(1f, (float) size / Math.max(b.getWidth(), b.getHeight()));
        Matrix m = new Matrix();
        m.postScale(s, s);
        m.postRotate(turn);
        b = Bitmap.createBitmap(b, 0, 0, b.getWidth(), b.getHeight(), m, true);
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        b.compress(Bitmap.CompressFormat.JPEG, 84, out);
        return out.toByteArray();
    }

    private static Uri uri(Map<String, Object> ref) {
        return ContentUris.withAppendedId(Json.yes(ref.get("video")) ? MediaStore.Video.Media.EXTERNAL_CONTENT_URI : MediaStore.Images.Media.EXTERNAL_CONTENT_URI, Json.lng(ref.get("id")));
    }

    private boolean has(String p) { return c.checkSelfPermission(p) == PackageManager.PERMISSION_GRANTED; }

    @Override public List<Photos.Pic> phonePhotos(Map<String, Object> job, AtomicBoolean cancel) throws IOException {
        int api = Build.VERSION.SDK_INT;
        List<String> want = new ArrayList<>();
        String img = api >= 33 ? "android.permission.READ_MEDIA_IMAGES" : "android.permission.READ_EXTERNAL_STORAGE";
        want.add(img);
        if (api >= 33) want.add("android.permission.READ_MEDIA_VIDEO");
        if (api >= 29) want.add("android.permission.ACCESS_MEDIA_LOCATION");
        boolean all = true;
        for (String p : want) all &= has(p);
        if (!all) window().permit(want.toArray(new String[0]));
        if (!has(img)) throw new Net.CloudError("Bez povolení k fotkám je nejde načíst. Povolit ho jde v nastavení telefonu u aplikace Časová osa.");
        File cf = new File(c.getCacheDir(), "exif-phone.json");
        Map<String, Object> old = new HashMap<>(), cache = new HashMap<>();
        try { old = Json.map(Json.parse(Conf.read(cf))); } catch (IOException ignored) { }
        List<Photos.Pic> out = new ArrayList<>();
        list(false, out, old, cache, job, cancel);
        if (api < 33 || has("android.permission.READ_MEDIA_VIDEO")) list(true, out, old, cache, job, cancel);
        Conf.write(cf, Json.write(cache));
        return out;
    }

    private void list(boolean video, List<Photos.Pic> out, Map<String, Object> old, Map<String, Object> cache, Map<String, Object> job, AtomicBoolean cancel) throws IOException {
        boolean geo = Build.VERSION.SDK_INT < 29;           // starší Android dává polohu přímo ve sloupcích
        List<String> col = new ArrayList<>(java.util.Arrays.asList("_id", "_display_name", "datetaken", "date_modified", "bucket_display_name"));
        if (!video) col.add("orientation");
        if (geo) { col.add("latitude"); col.add("longitude"); }
        Uri base = video ? MediaStore.Video.Media.EXTERNAL_CONTENT_URI : MediaStore.Images.Media.EXTERNAL_CONTENT_URI;
        ContentResolver cr = c.getContentResolver();
        try (Cursor q = cr.query(base, col.toArray(new String[0]), null, null, null)) {
            if (q == null) throw new Net.CloudError("Fotky v telefonu se nepodařilo načíst.");
            job.put("read", Json.lng(job.get("read")) + q.getCount());
            while (q.moveToNext()) {
                Cloud.stop(cancel);
                job.put("done", (long) out.size() + 1);
                String name = q.isNull(1) ? "" : q.getString(1), dir = q.isNull(4) ? "" : q.getString(4);
                if (dir.toLowerCase(java.util.Locale.ROOT).startsWith("screenshot") || name.matches("(IMG|VID)-\\d{8}-WA\\d+.*")) continue;     // snímky obrazovky a obrázky z WhatsAppu
                long id = q.getLong(0);
                Photos.Pic p = new Photos.Pic("phone:" + (video ? "v" : "") + id, name, video, Json.obj("id", id, "video", video, "rot", video ? 0L : q.getLong(5), "hash", q.getString(3)));
                if (geo && !q.isNull(col.size() - 1)) { p.la = q.getDouble(col.size() - 2); p.lo = q.getDouble(col.size() - 1); }
                if (!video) {
                    String k = id + ":" + q.getString(3);
                    Object v = old.get(k);
                    if (v == null) v = Json.arr(Photos.exif(first(cr, ContentUris.withAppendedId(base, id))));
                    cache.put(k, v);
                    List<Object> x = Json.list(v);
                    if (x.get(0) != null) p.w = Json.lng(x.get(0));
                    if (x.get(1) != null && x.get(2) != null) { p.la = Json.num(x.get(1)); p.lo = Json.num(x.get(2)); }
                }
                if (p.w == null) p.w = Photos.fromName(name);
                if (p.w == null && !q.isNull(2) && q.getLong(2) > 0) { long t = q.getLong(2) / 1000; p.w = t + Geo.localOff(t); }
                out.add(p);
            }
        }
    }

    /** Začátek souboru i s polohou; bez povolení k poloze ji systém vynechá. */
    private byte[] first(ContentResolver cr, Uri u) {
        if (Build.VERSION.SDK_INT >= 29 && has("android.permission.ACCESS_MEDIA_LOCATION")) {
            try (InputStream in = cr.openInputStream(u.buildUpon().appendQueryParameter("requireOriginal", "1").build())) { return Net.all(in, 262144); } catch (IOException | RuntimeException ignored) { }
        }
        try (InputStream in = cr.openInputStream(u)) { return Net.all(in, 262144); } catch (IOException | RuntimeException e) { return new byte[0]; }
    }

    @Override public byte[] phoneThumb(Map<String, Object> ref, boolean big) throws IOException {
        int size = big ? 1600 : 400;
        Uri u = uri(ref);
        Bitmap b = null;
        if (Json.yes(ref.get("video"))) {
            MediaMetadataRetriever m = new MediaMetadataRetriever();
            try { m.setDataSource(c, u); b = m.getFrameAtTime(); } catch (RuntimeException ignored) { } finally { try { m.release(); } catch (Exception ignored) { } }
        } else {
            BitmapFactory.Options o = new BitmapFactory.Options();
            o.inJustDecodeBounds = true;
            try (InputStream in = c.getContentResolver().openInputStream(u)) { BitmapFactory.decodeStream(in, null, o); } catch (SecurityException e) { throw new Net.CloudError("K fotkám chybí povolení."); }
            int k = 1;
            while (Math.max(o.outWidth, o.outHeight) / (k * 2) >= size) k *= 2;
            o.inJustDecodeBounds = false;
            o.inSampleSize = k;
            try (InputStream in = c.getContentResolver().openInputStream(u)) { b = BitmapFactory.decodeStream(in, null, o); }
        }
        if (b == null) throw new Net.CloudError("Náhled není k dispozici.", 404);
        return jpeg(b, size, (int) Json.num(ref.get("rot")));
    }

}
