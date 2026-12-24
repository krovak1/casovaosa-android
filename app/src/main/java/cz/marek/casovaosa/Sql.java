package cz.marek.casovaosa;

import java.util.List;

/** Tenká vrstva nad SQLite: v telefonu android.database, v testech na počítači JDBC. Čísla vrací jako Long a Double. */
interface Sql {
    void exec(String sql, Object... a);
    List<Object[]> query(String sql, Object... a);
    void begin();
    /** Konec transakce; ok=false změny zahodí. */
    void end(boolean ok);
    void close();

    interface Opener { Sql open(java.io.File f); }
}
