package cz.marek.casovaosa;

import android.app.Application;

/** Jádro žije déle než okno, takže rozdělaná úloha přežije i zavření obrazovky. */
public final class App extends Application {
    static Core core;
    static Phone phone;

    @Override public void onCreate() {
        super.onCreate();
        String v = "";
        try { v = getPackageManager().getPackageInfo(getPackageName(), 0).versionName; } catch (android.content.pm.PackageManager.NameNotFoundException ignored) { }
        Net.UA = "CasovaOsa/" + v + " (Android; +https://github.com/krovak1/casovaosa-android)";
        phone = new Phone(this);
        core = new Core(phone, AndroidSql.OPEN, getFilesDir(), getCacheDir(), v);
        Follow.start(this);
        new Thread("uklid") { @Override public void run() { core.trim(); } }.start();
    }
}
