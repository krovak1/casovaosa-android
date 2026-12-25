package cz.marek.casovaosa;

import android.app.job.JobParameters;
import android.app.job.JobService;

/** Naplánované úlohy: hlídá, že sledování běží, a ukládá zapsané dny do cloudu. */
public final class Watch extends JobService {
    static final int GUARD = 1, WIFI = 2, DATA = 3;

    @Override public boolean onStartJob(final JobParameters p) {
        Follow.start(this);
        if (p.getJobId() == GUARD) { new Thread() { @Override public void run() { Follow.ask(Watch.this); jobFinished(p, false); } }.start(); return true; }
        new Thread("cloud") { @Override public void run() {
            try {
                long last = 0;
                Object sid = App.core.conf.load().get("autosync");
                if (sid != null) last = Json.lng(App.core.db.get("last-" + sid));
                if (p.getJobId() == WIFI || System.currentTimeMillis() / 1000 - last > 20 * 3600) App.core.syncNow();
            } finally { jobFinished(p, false); }
        } }.start();
        return true;
    }

    @Override public boolean onStopJob(JobParameters p) { return false; }
}
