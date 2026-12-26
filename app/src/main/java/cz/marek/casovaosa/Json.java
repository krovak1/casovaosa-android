package cz.marek.casovaosa;

import java.io.IOException;
import java.io.Reader;
import java.io.StringReader;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/** Malý JSON: čte i po částech, takže export o stovkách MB nemusí být celý v paměti. Objekt = Map, pole = List, čísla = Long, Double, nebo BigInteger, když se do Long nevejdou. */
final class Json {
    static final class Bad extends IOException {
        Bad(String m) { super(m); }
    }

    private final Reader r;
    private final char[] buf = new char[1 << 16];
    private int pos, len, depth;

    Json(Reader r) { this.r = r; }

    static Object parse(String s) throws IOException {
        Json j = new Json(new StringReader(s));
        Object v = j.value();
        if (j.peek() != -1) throw new Bad("Za koncem dat něco je");
        return v;
    }

    @SuppressWarnings("unchecked")
    static Map<String, Object> map(Object o) { return o instanceof Map ? (Map<String, Object>) o : new LinkedHashMap<String, Object>(); }

    @SuppressWarnings("unchecked")
    static List<Object> list(Object o) { return o instanceof List ? (List<Object>) o : new ArrayList<Object>(); }

    static String str(Object o) { return o == null ? "" : o.toString(); }

    static double num(Object o) {
        if (o instanceof Number) return ((Number) o).doubleValue();
        try { return o == null ? 0 : Double.parseDouble(o.toString()); } catch (NumberFormatException e) { return 0; }
    }

    static long lng(Object o) { return o instanceof Long ? (Long) o : (long) num(o); }

    static boolean yes(Object o) { return Boolean.TRUE.equals(o); }

    static Map<String, Object> obj(Object... kv) {
        Map<String, Object> m = new LinkedHashMap<>();
        for (int i = 0; i < kv.length; i += 2) m.put((String) kv[i], kv[i + 1]);
        return m;
    }

    static List<Object> arr(Object... v) { return new ArrayList<>(Arrays.asList(v)); }

    /** Rovnost, která nerozlišuje 15 a 15.0. */
    static boolean same(Object a, Object b) {
        if (a instanceof Number && b instanceof Number) return ((Number) a).doubleValue() == ((Number) b).doubleValue();
        if (a instanceof Map && b instanceof Map) {
            Map<String, Object> x = map(a), y = map(b);
            if (x.size() != y.size()) return false;
            for (Map.Entry<String, Object> e : x.entrySet()) if (!y.containsKey(e.getKey()) || !same(e.getValue(), y.get(e.getKey()))) return false;
            return true;
        }
        if (a instanceof List && b instanceof List) {
            List<Object> x = list(a), y = list(b);
            if (x.size() != y.size()) return false;
            for (int i = 0; i < x.size(); i++) if (!same(x.get(i), y.get(i))) return false;
            return true;
        }
        return a == null ? b == null : a.equals(b);
    }

    // ---------------------------------------------------------------- čtení
    private int raw() throws IOException {
        if (pos == len) { len = r.read(buf); pos = 0; if (len <= 0) { len = 0; return -1; } }
        return buf[pos++];
    }

    int peek() throws IOException {
        while (true) {
            if (pos == len) { len = r.read(buf); pos = 0; if (len <= 0) { len = 0; return -1; } }
            char c = buf[pos];
            if (c == ' ' || c == '\n' || c == '\r' || c == '\t' || c == '\uFEFF') pos++; else return c;
        }
    }

    private void need(char c) throws IOException { if (peek() != c) throw new Bad("Chybí " + c); pos++; }

    /** Projde pole prvek po prvku; další prvek, nebo END. První volání čeká začátek pole. */
    static final Object END = new Object();

    void open(char c) throws IOException { need(c); }

    Object item(boolean first) throws IOException {
        int c = peek();
        if (c == ']') { pos++; return END; }
        if (!first) { need(','); }
        return value();
    }

    /** Další klíč otevřeného objektu, null na konci. */
    String key(boolean first) throws IOException {
        int c = peek();
        if (c == '}') { pos++; return null; }
        if (!first) { need(','); peek(); }
        String k = string();
        need(':');
        return k;
    }

    Object value() throws IOException {
        int c = peek();
        if (++depth > 200) throw new Bad("Příliš hluboké zanoření");
        try {
            if (c == '{') {
                pos++;
                Map<String, Object> m = new LinkedHashMap<>();
                for (String k = key(true); k != null; k = key(false)) m.put(k, value());
                return m;
            }
            if (c == '[') {
                pos++;
                List<Object> l = new ArrayList<>();
                for (Object v = item(true); v != END; v = item(false)) l.add(v);
                return l;
            }
            if (c == '"') return string();
            StringBuilder b = new StringBuilder();
            while (true) {
                int x = raw();
                if (x == -1) break;
                if (x == ',' || x == '}' || x == ']' || x == ' ' || x == '\n' || x == '\r' || x == '\t') { pos--; break; }
                b.append((char) x);
                if (b.length() > 400) throw new Bad("Neplatná hodnota");
            }
            String s = b.toString();
            if (s.equals("true")) return Boolean.TRUE;
            if (s.equals("false")) return Boolean.FALSE;
            if (s.equals("null")) return null;
            try {
                if (s.indexOf('.') < 0 && s.indexOf('e') < 0 && s.indexOf('E') < 0) return s.length() < 19 ? (Object) Long.valueOf(s) : big(s);
                return Double.valueOf(s);
            } catch (NumberFormatException e) { throw new Bad("Neplatná hodnota"); }
        } finally { depth--; }
    }

    /** pCloud posílá otisky souborů jako 64bitová čísla bez znaménka, ta se do long nevejdou. */
    private static Object big(String s) { java.math.BigInteger b = new java.math.BigInteger(s); return b.bitLength() < 64 ? (Object) b.longValue() : b; }

    private String string() throws IOException {
        need('"');
        StringBuilder b = null;
        int st = pos;
        while (true) {
            if (pos == len) {
                if (b == null) b = new StringBuilder();
                b.append(buf, st, pos - st);
                len = r.read(buf);
                pos = st = 0;
                if (len <= 0) { len = 0; throw new Bad("Neukončený text"); }
            }
            char c = buf[pos];
            if (c == '"') {
                String s = b == null ? new String(buf, st, pos - st) : b.append(buf, st, pos - st).toString();
                pos++;
                return s;
            }
            if (c == '\\') {
                if (b == null) b = new StringBuilder();
                b.append(buf, st, pos - st);
                pos++;
                int e = raw();
                switch (e) {
                    case 'n': b.append('\n'); break;
                    case 't': b.append('\t'); break;
                    case 'r': b.append('\r'); break;
                    case 'b': b.append('\b'); break;
                    case 'f': b.append('\f'); break;
                    case 'u':
                        int v = 0;
                        for (int i = 0; i < 4; i++) { int d = Character.digit((char) raw(), 16); if (d < 0) throw new Bad("Neplatný znak"); v = v * 16 + d; }
                        b.append((char) v);
                        break;
                    case -1: throw new Bad("Neukončený text");
                    default: b.append((char) e);
                }
                st = pos;
            } else pos++;
        }
    }

    // ---------------------------------------------------------------- zápis
    static String write(Object o) { StringBuilder b = new StringBuilder(); write(o, b); return b.toString(); }

    static void write(Object o, StringBuilder b) {
        if (o == null) b.append("null");
        else if (o instanceof Map) {
            b.append('{');
            boolean f = true;
            for (Map.Entry<String, Object> e : map(o).entrySet()) { if (!f) b.append(','); f = false; quote(e.getKey(), b); b.append(':'); write(e.getValue(), b); }
            b.append('}');
        } else if (o instanceof List) {
            b.append('[');
            boolean f = true;
            for (Object v : list(o)) { if (!f) b.append(','); f = false; write(v, b); }
            b.append(']');
        } else if (o instanceof Double) {
            double d = (Double) o;
            if (Double.isNaN(d) || Double.isInfinite(d)) b.append("null"); else b.append(d);
        } else if (o instanceof Number || o instanceof Boolean) b.append(o);
        else quote(o.toString(), b);
    }

    private static void quote(String s, StringBuilder b) {
        b.append('"');
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            if (c == '"' || c == '\\') b.append('\\').append(c);
            else if (c < 32 || c == '\u2028' || c == '\u2029') b.append(String.format("\\u%04x", (int) c));
            else b.append(c);
        }
        b.append('"');
    }
}
