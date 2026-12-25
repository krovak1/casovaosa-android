package cz.marek.casovaosa;

import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;

/** Po zapnutí telefonu a po aktualizaci aplikace sledování pokračuje samo. */
public final class Boot extends BroadcastReceiver {
    @Override public void onReceive(Context c, Intent i) { Follow.start(c.getApplicationContext()); }
}
