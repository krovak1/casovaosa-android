package cz.marek.casovaosa;

import android.database.Cursor;
import android.database.sqlite.SQLiteDatabase;
import java.io.File;
import java.util.ArrayList;
import java.util.List;

final class AndroidSql implements Sql {
    static final Sql.Opener OPEN = new Sql.Opener() { @Override public Sql open(File f) { return new AndroidSql(f); } };
    private final SQLiteDatabase d;

    private AndroidSql(File f) { d = SQLiteDatabase.openDatabase(f.getPath(), null, SQLiteDatabase.CREATE_IF_NECESSARY | SQLiteDatabase.NO_LOCALIZED_COLLATORS); }

    @Override public void exec(String sql, Object... a) { if (a.length == 0) d.execSQL(sql); else d.execSQL(sql, a); }

    @Override public List<Object[]> query(String sql, Object... a) {
        String[] s = new String[a.length];
        for (int i = 0; i < s.length; i++) s[i] = String.valueOf(a[i]);
        List<Object[]> out = new ArrayList<>();
        try (Cursor c = d.rawQuery(sql, s)) {
            while (c.moveToNext()) {
                Object[] r = new Object[c.getColumnCount()];
                for (int i = 0; i < r.length; i++) {
                    int t = c.getType(i);
                    r[i] = t == Cursor.FIELD_TYPE_NULL ? null : t == Cursor.FIELD_TYPE_INTEGER ? (Object) c.getLong(i) : t == Cursor.FIELD_TYPE_FLOAT ? (Object) c.getDouble(i) : c.getString(i);
                }
                out.add(r);
            }
        }
        return out;
    }

    @Override public void begin() { d.beginTransaction(); }
    @Override public void end(boolean ok) { if (ok) d.setTransactionSuccessful(); d.endTransaction(); }
    @Override public void close() { d.close(); }
}
