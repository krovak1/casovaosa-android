package cz.marek.casovaosa;

import android.app.AlarmManager;
import android.app.Notification;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.Service;
import android.app.job.JobInfo;
import android.app.job.JobScheduler;
import android.content.ComponentName;
import android.content.Context;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.hardware.Sensor;
import android.hardware.SensorEvent;
import android.hardware.SensorEventListener;
import android.hardware.SensorManager;
import android.hardware.TriggerEvent;
import android.hardware.TriggerEventListener;
import android.location.Location;
import android.location.LocationListener;
import android.location.LocationManager;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.HandlerThread;
import android.os.IBinder;
import java.util.List;

/**
 * Sledování polohy na pozadí. O tom, co má kdy běžet, rozhoduje Track; tady se to jen zapíná a vypíná.
 * Na místě běží jen čidlo pohybu (hlídá ho samostatný úsporný čip) a jednou za 8 minut poloha podle sítě. GPS jede jen cestou.
 */
public final class Follow extends Service implements LocationListener, SensorEventListener {
    static volatile boolean running;
    static final String PULSE = "cz.marek.casovaosa.PULSE";
    private static final int ALWAYS = 1, ASK = 2;

    private HandlerThread thread;
    private Handler h;
    private LocationManager lm;
    private SensorManager sm;
    private Sensor motion, steps;
    private boolean armed;
    private int now = -1;
    private TriggerEventListener trigger;
    private final Runnable check = new Runnable() { @Override public void run() { apply(); } };

    // ---------------------------------------------------------------- spuštění
    static boolean has(Context c, String p) { return c.checkSelfPermission(p) == PackageManager.PERMISSION_GRANTED; }

    static boolean fine(Context c) { return has(c, "android.permission.ACCESS_FINE_LOCATION"); }

    static boolean always(Context c) { return fine(c) && (Build.VERSION.SDK_INT < 29 || has(c, "android.permission.ACCESS_BACKGROUND_LOCATION")); }

    /** Spustí sledování, pokud ho uživatel zapnul. Na pozadí to Android dovolí jen s povolením „vždy“. */
    static void start(Context c) {
        if (running || !Json.yes(App.core.conf.load().get("follow")) || !(always(c) || fine(c) && MainActivity.visible)) return;
        try { Context.class.getMethod("startForegroundService", Intent.class).invoke(c, new Intent(c, Follow.class)); }        // API 26; přes reflexi, aby šla aplikace sestavit i bez Android SDK
        catch (ReflectiveOperationException | RuntimeException ignored) { }                                                    // z pozadí teď ne, zkusí to znovu hlídač Watch
        plan(c);
    }

    /** Hlídač po 15 minutách a ukládání do cloudu: na wi-fi po 3 hodinách, na mobilních datech nejvýš jednou denně. */
    static void plan(Context c) {
        JobScheduler s = (JobScheduler) c.getSystemService(Context.JOB_SCHEDULER_SERVICE);
        for (JobInfo j : s.getAllPendingJobs()) if (j.getId() == Watch.GUARD) return;
        ComponentName n = new ComponentName(c, Watch.class);
        s.schedule(new JobInfo.Builder(Watch.GUARD, n).setPeriodic(15 * 60000L).setPersisted(true).build());
        s.schedule(new JobInfo.Builder(Watch.WIFI, n).setPeriodic(3 * 3600000L).setRequiredNetworkType(JobInfo.NETWORK_TYPE_UNMETERED).setPersisted(true).build());
        s.schedule(new JobInfo.Builder(Watch.DATA, n).setPeriodic(24 * 3600000L).setRequiredNetworkType(JobInfo.NETWORK_TYPE_ANY).setPersisted(true).build());
    }

    static void stop(Context c) {
        c.stopService(new Intent(c, Follow.class));
        JobScheduler s = (JobScheduler) c.getSystemService(Context.JOB_SCHEDULER_SERVICE);
        for (int i : new int[]{Watch.GUARD, Watch.WIFI, Watch.DATA}) s.cancel(i);
    }

    // ---------------------------------------------------------------- oznámení
    private static PendingIntent open(Context c) { return PendingIntent.getActivity(c, 0, new Intent(c, MainActivity.class).setFlags(Intent.FLAG_ACTIVITY_NEW_TASK), PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE); }

    private static Notification note(Context c, String channel, String name, int importance, String title, String text) {
        try {
            Class<?> k = Class.forName("android.app.NotificationChannel");
            Object ch = k.getConstructor(String.class, CharSequence.class, int.class).newInstance(channel, name, importance);
            k.getMethod("setShowBadge", boolean.class).invoke(ch, importance > 2);
            NotificationManager.class.getMethod("createNotificationChannel", k).invoke(c.getSystemService(Context.NOTIFICATION_SERVICE), ch);
            Notification.Builder b = Notification.Builder.class.getConstructor(Context.class, String.class).newInstance(c, channel);
            return b.setSmallIcon(R.drawable.ic_stopa).setContentTitle(title).setContentText(text).setContentIntent(open(c)).setAutoCancel(importance > 2).build();
        } catch (ReflectiveOperationException e) { throw new IllegalStateException(e); }
    }

    /** Jednou denně k večeru, a jen když je co doplnit. */
    static void ask(Context c) {
        try {
            java.util.Calendar t = java.util.Calendar.getInstance();
            String day = java.time.LocalDate.now().toString();
            int hour = t.get(java.util.Calendar.HOUR_OF_DAY);
            if (hour < 18 || hour > 21 || day.equals(App.core.db.get("asked"))) return;
            int n = App.core.questions();
            if (n == 0) return;
            App.core.db.set("asked", day);
            ((NotificationManager) c.getSystemService(Context.NOTIFICATION_SERVICE)).notify(ASK, note(c, "dotazy", "Doplnění dne", 3, "Doplníte dnešek?", "Něco z cest nedokážu poznat sám. Stačí pár klepnutí."));
        } catch (RuntimeException ignored) { }
    }

    // ---------------------------------------------------------------- služba
    @Override public IBinder onBind(Intent i) { return null; }

    @Override public void onCreate() {
        super.onCreate();
        try { startForeground(ALWAYS, note(this, "sledovani", "Sledování polohy", 2, "Časová osa zapisuje, kde jste", "GPS se zapíná jen cestou.")); }       // typ „location“ je v manifestu
        catch (RuntimeException e) { stopSelf(); return; }
        running = true;
        lm = (LocationManager) getSystemService(LOCATION_SERVICE);
        sm = (SensorManager) getSystemService(SENSOR_SERVICE);
        motion = sm.getDefaultSensor(Sensor.TYPE_SIGNIFICANT_MOTION);
        steps = Build.VERSION.SDK_INT < 29 || has(this, "android.permission.ACTIVITY_RECOGNITION") ? sm.getDefaultSensor(Sensor.TYPE_STEP_COUNTER) : null;
        thread = new HandlerThread("poloha");
        thread.start();
        h = new Handler(thread.getLooper());
        trigger = new TriggerEventListener() { @Override public void onTrigger(TriggerEvent e) { h.post(new Runnable() { @Override public void run() { armed = false; App.core.track.motion(sec()); apply(); } }); } };
        h.post(new Runnable() { @Override public void run() {
            if (!fine(Follow.this)) { stopSelf(); return; }
            listen(LocationManager.PASSIVE_PROVIDER, 60, false);
            apply();
        } });
    }

    @Override public int onStartCommand(final Intent i, int f, int id) {
        // jen v ladicím sestavení: zkouška v emulátoru, který nemá čidlo pohybu ani polohu podle sítě
        if (i != null && i.hasExtra("la") && h != null && (getApplicationInfo().flags & android.content.pm.ApplicationInfo.FLAG_DEBUGGABLE) != 0)
            h.post(new Runnable() { @Override public void run() { App.core.track.fix(sec(), i.getFloatExtra("la", 0), i.getFloatExtra("lo", 0), 20, 0, false); apply(); } });
        if (i != null && PULSE.equals(i.getAction()) && h != null) h.post(new Runnable() { @Override public void run() { App.core.track.pulse(sec()); apply(); ask(Follow.this); } });
        return START_STICKY;
    }

    @Override public void onDestroy() {
        running = false;
        if (thread != null) {
            lm.removeUpdates(this);
            lm.removeUpdates(gps);
            sm.unregisterListener(this);
            if (motion != null) sm.cancelTriggerSensor(trigger, motion);
            ((AlarmManager) getSystemService(ALARM_SERVICE)).cancel(pulse());
            h.post(new Runnable() { @Override public void run() { App.core.track.flush(); } });
            thread.quitSafely();
        }
        super.onDestroy();
    }

    private static long sec() { return System.currentTimeMillis() / 1000; }

    private PendingIntent pulse() { return PendingIntent.getService(this, 1, new Intent(this, Follow.class).setAction(PULSE), PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE); }

    private void listen(String provider, int every, boolean own) {
        try { if (lm.getAllProviders().contains(provider)) lm.requestLocationUpdates(provider, every * 1000L, 0, own ? gps : this, thread.getLooper()); } catch (SecurityException | IllegalArgumentException ignored) { }
    }

    private String net() {
        List<String> l = lm.getAllProviders();
        return l.contains(LocationManager.NETWORK_PROVIDER) ? LocationManager.NETWORK_PROVIDER : l.contains("fused") ? "fused" : null;
    }

    /** Přepne zdroje polohy podle toho, co chce Track. Volá se po každé události. */
    private void apply() {
        long t = sec();
        int want = App.core.track.want(t);
        if (want != now) {
            boolean was = now == Track.GPS;
            if (was && want != Track.GPS) lm.removeUpdates(gps);
            if (now == -1 || (now == Track.STILL) != (want == Track.STILL)) {
                boolean still = want == Track.STILL;
                lm.removeUpdates(this);
                listen(LocationManager.PASSIVE_PROVIDER, 60, false);
                String n = net();
                if (n != null) listen(n, still ? motion == null ? 180 : Track.STILL_EVERY : Track.NET_EVERY, false);
                else if (still) listen(LocationManager.GPS_PROVIDER, 900, false);         // telefon bez polohy podle sítě
                if (steps != null) { sm.unregisterListener(this); if (!still) sm.registerListener(this, steps, SensorManager.SENSOR_DELAY_NORMAL, 20_000_000, h); }
                // kontrola pro případ, že žádná poloha nepřichází; nepřesný budík telefon zbytečně nebudí
                AlarmManager a = (AlarmManager) getSystemService(ALARM_SERVICE);
                a.cancel(pulse());
            }
            if (want == Track.GPS && !was) listen(LocationManager.GPS_PROVIDER, Track.GPS_EVERY, true);
            now = want;
        }
        ((AlarmManager) getSystemService(ALARM_SERVICE)).setAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, System.currentTimeMillis() + (want == Track.STILL ? 1800000 : 300000), pulse());
        h.removeCallbacks(check);
        if (want == Track.STILL && !armed && motion != null) {
            long wait = App.core.track.armAfter() - t;
            if (wait <= 0) armed = sm.requestTriggerSensor(trigger, motion); else h.postDelayed(check, wait * 1000);
        }
        if (want != Track.STILL) h.postDelayed(check, 60000);
    }

    // ---------------------------------------------------------------- události
    private void got(Location l) {
        App.core.track.fix(l.getTime() / 1000, l.getLatitude(), l.getLongitude(), l.hasAccuracy() ? l.getAccuracy() : 100, l.hasSpeed() ? l.getSpeed() : 0, LocationManager.GPS_PROVIDER.equals(l.getProvider()));
        apply();
    }

    /** GPS má vlastního posluchače, aby šla vypnout samostatně. */
    private final LocationListener gps = new LocationListener() {
        @Override public void onLocationChanged(Location l) { got(l); }
        @Override public void onStatusChanged(String p, int s, Bundle b) { }
        @Override public void onProviderEnabled(String p) { }
        @Override public void onProviderDisabled(String p) { }
    };

    @Override public void onLocationChanged(Location l) { got(l); }
    @Override public void onStatusChanged(String p, int s, Bundle b) { }
    @Override public void onProviderEnabled(String p) { }
    @Override public void onProviderDisabled(String p) { }
    @Override public void onSensorChanged(SensorEvent e) { App.core.track.steps(sec(), (long) e.values[0]); }
    @Override public void onAccuracyChanged(Sensor s, int a) { }
}
