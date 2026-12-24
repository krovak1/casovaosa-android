package cz.marek.casovaosa;

import java.io.File;
import java.sql.*;
import java.util.*;

/** SQLite na počítači, jen pro testy. */
final class Jdbc implements Sql {
    static final Sql.Opener OPEN = new Sql.Opener() { public Sql open(File f) { return new Jdbc(f); } };
    private final Connection c;
    private Jdbc(File f) { try { c = DriverManager.getConnection("jdbc:sqlite:" + f.getPath()); } catch (SQLException e) { throw new RuntimeException(e); } }
    private PreparedStatement st(String q, Object[] a) throws SQLException { PreparedStatement s = c.prepareStatement(q); for (int i = 0; i < a.length; i++) s.setObject(i + 1, a[i]); return s; }
    public synchronized void exec(String q, Object... a) { try (PreparedStatement s = st(q, a)) { s.execute(); } catch (SQLException e) { throw new RuntimeException(e); } }
    public synchronized List<Object[]> query(String q, Object... a) {
        try (PreparedStatement s = st(q, a); ResultSet r = s.executeQuery()) {
            List<Object[]> l = new ArrayList<>();
            int n = r.getMetaData().getColumnCount();
            while (r.next()) { Object[] x = new Object[n]; for (int i = 0; i < n; i++) { Object o = r.getObject(i + 1); x[i] = o instanceof Integer ? Long.valueOf((Integer) o) : o; } l.add(x); }
            return l;
        } catch (SQLException e) { throw new RuntimeException(e); }
    }
    public void begin() { try { c.setAutoCommit(false); } catch (SQLException e) { throw new RuntimeException(e); } }
    public void end(boolean ok) { try { if (ok) c.commit(); else c.rollback(); c.setAutoCommit(true); } catch (SQLException e) { throw new RuntimeException(e); } }
    public void close() { try { c.close(); } catch (SQLException e) { throw new RuntimeException(e); } }
}
